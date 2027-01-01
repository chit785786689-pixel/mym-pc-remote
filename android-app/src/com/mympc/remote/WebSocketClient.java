package com.mympc.remote;

import android.util.Base64;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.util.Collections;

/**
 * Lightweight RFC 6455 WebSocket client supporting ws:// and wss:// (TLS + SNI)
 * with zero external dependencies.
 */
public class WebSocketClient {
    public interface Listener {
        void onOpen();
        void onText(String text);
        void onBinary(byte[] data);
        void onClose(String reason);
        void onError(String message);
    }

    private final URI uri;
    private final Listener listener;
    private final SecureRandom rng = new SecureRandom();
    private final Object writeLock = new Object();

    private volatile Socket socket;
    private volatile OutputStream out;
    private volatile boolean open = false;
    private volatile boolean closed = false;
    private Thread readerThread;

    public WebSocketClient(String url, Listener listener) {
        this.uri = URI.create(url);
        this.listener = listener;
    }

    public boolean isOpen() {
        return open && !closed;
    }

    public void connect() {
        readerThread = new Thread(this::runLoop, "MYM-WS-Reader");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    private void runLoop() {
        try {
            String scheme = uri.getScheme() == null ? "wss" : uri.getScheme().toLowerCase();
            boolean secure = "wss".equals(scheme) || "https".equals(scheme);
            String host = uri.getHost();
            int port = uri.getPort();
            if (port <= 0) port = secure ? 443 : 80;

            String path = uri.getRawPath();
            if (path == null || path.isEmpty()) path = "/";
            if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
                path += "?" + uri.getRawQuery();
            }

            Socket rawSocket = new Socket();
            rawSocket.connect(new InetSocketAddress(host, port), 15000);
            rawSocket.setTcpNoDelay(true);
            rawSocket.setSoTimeout(0);

            if (secure) {
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket ssl = (SSLSocket) factory.createSocket(rawSocket, host, port, true);
                try {
                    SSLParameters params = ssl.getSSLParameters();
                    params.setServerNames(Collections.singletonList(new SNIHostName(host)));
                    ssl.setSSLParameters(params);
                } catch (Throwable ignored) {
                    // Older devices may handle SNI via createSocket(host, port)
                }
                ssl.startHandshake();
                socket = ssl;
            } else {
                socket = rawSocket;
            }

            out = socket.getOutputStream();
            InputStream in = new BufferedInputStream(socket.getInputStream(), 32768);

            // Send HTTP/1.1 WebSocket Upgrade Handshake
            byte[] keyBytes = new byte[16];
            rng.nextBytes(keyBytes);
            String wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP);
            String hostHeader = ((secure && port == 443) || (!secure && port == 80))
                    ? host : (host + ":" + port);

            String req = "GET " + path + " HTTP/1.1\r\n"
                    + "Host: " + hostHeader + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + "User-Agent: MYM-PC-Remote-Android/1.0\r\n"
                    + "\r\n";

            synchronized (writeLock) {
                out.write(req.getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }

            // Read HTTP status & headers
            String statusLine = readHeaderLine(in);
            if (statusLine == null || !statusLine.contains("101")) {
                throw new IOException("Handshake failed: " + statusLine);
            }
            while (true) {
                String line = readHeaderLine(in);
                if (line == null || line.isEmpty()) break;
            }

            open = true;
            listener.onOpen();

            // Read RFC 6455 frames
            ByteArrayOutputStream fragBuf = null;
            int fragOpcode = -1;

            while (!closed) {
                int b0 = in.read();
                if (b0 == -1) break;
                int b1 = in.read();
                if (b1 == -1) break;

                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;

                if (len == 126) {
                    len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) {
                        int b = in.read();
                        if (b == -1) throw new EOFException("Unexpected EOF in 64-bit length");
                        len = (len << 8) | (b & 0xFF);
                    }
                }

                if (len < 0 || len > 16 * 1024 * 1024) {
                    throw new IOException("Frame payload too large: " + len);
                }

                byte[] maskKey = null;
                if (masked) {
                    maskKey = new byte[4];
                    readFully(in, maskKey, 0, 4);
                }

                byte[] payload = new byte[(int) len];
                if (len > 0) {
                    readFully(in, payload, 0, (int) len);
                    if (masked) {
                        for (int i = 0; i < payload.length; i++) {
                            payload[i] ^= maskKey[i & 3];
                        }
                    }
                }

                if (opcode == 0x8) { // Close
                    sendFrame(0x8, new byte[0]);
                    break;
                } else if (opcode == 0x9) { // Ping -> Pong
                    sendFrame(0xA, payload);
                } else if (opcode == 0xA) { // Pong
                    // Ignore
                } else if (opcode == 0x1 || opcode == 0x2) {
                    if (fin) {
                        dispatchData(opcode, payload);
                    } else {
                        fragOpcode = opcode;
                        fragBuf = new ByteArrayOutputStream();
                        fragBuf.write(payload);
                    }
                } else if (opcode == 0x0 && fragBuf != null) {
                    fragBuf.write(payload);
                    if (fin) {
                        byte[] complete = fragBuf.toByteArray();
                        int op = fragOpcode;
                        fragBuf = null;
                        fragOpcode = -1;
                        dispatchData(op, complete);
                    }
                }
            }
        } catch (Exception e) {
            if (!closed) {
                listener.onError(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            }
        } finally {
            open = false;
            closeQuietly();
            listener.onClose("Connection closed");
        }
    }

    private void dispatchData(int opcode, byte[] payload) {
        if (opcode == 0x1) {
            listener.onText(new String(payload, StandardCharsets.UTF_8));
        } else if (opcode == 0x2) {
            listener.onBinary(payload);
        }
    }

    public boolean sendText(String text) {
        if (!isOpen()) return false;
        return sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    public boolean sendBinary(byte[] data) {
        if (!isOpen()) return false;
        return sendFrame(0x2, data);
    }

    public void sendPing() {
        if (!isOpen()) return;
        sendFrame(0x9, new byte[0]);
    }

    private boolean sendFrame(int opcode, byte[] payload) {
        synchronized (writeLock) {
            OutputStream os = out;
            if (os == null || closed) return false;
            try {
                int len = payload.length;
                byte[] mask = new byte[4];
                rng.nextBytes(mask);

                ByteArrayOutputStream frame = new ByteArrayOutputStream(len + 14);
                frame.write(0x80 | (opcode & 0x0F));
                if (len <= 125) {
                    frame.write(0x80 | len);
                } else if (len <= 65535) {
                    frame.write(0x80 | 126);
                    frame.write((len >> 8) & 0xFF);
                    frame.write(len & 0xFF);
                } else {
                    frame.write(0x80 | 127);
                    long l = len;
                    for (int i = 7; i >= 0; i--) {
                        frame.write((int) ((l >> (i * 8)) & 0xFF));
                    }
                }
                frame.write(mask);
                byte[] masked = new byte[len];
                for (int i = 0; i < len; i++) {
                    masked[i] = (byte) (payload[i] ^ mask[i & 3]);
                }
                frame.write(masked);
                os.write(frame.toByteArray());
                os.flush();
                return true;
            } catch (IOException e) {
                return false;
            }
        }
    }

    public void close() {
        closed = true;
        open = false;
        closeQuietly();
    }

    private void closeQuietly() {
        Socket s = socket;
        socket = null;
        out = null;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int read = 0;
        while (read < len) {
            int n = in.read(buf, off + read, len - read);
            if (n == -1) throw new EOFException("Stream ended early");
            read += n;
        }
    }

    private static String readHeaderLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b == -1) {
                return baos.size() == 0 ? null : baos.toString("ISO-8859-1");
            }
            if (b == '\n') {
                byte[] bytes = baos.toByteArray();
                int end = bytes.length;
                if (end > 0 && prev == '\r') end--;
                return new String(bytes, 0, end, StandardCharsets.ISO_8859_1);
            }
            baos.write(b);
            prev = b;
        }
    }
}
