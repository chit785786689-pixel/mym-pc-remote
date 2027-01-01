package com.mympc.remote;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * Handles bidirectional chunked File / Photo / Video transfer (0x02 binary frames)
 * between Android and PC with MediaStore Gallery/Downloads integration.
 */
public class FileTransferHelper {
    public static final int CHUNK_SIZE = 131072; // 128 KB
    private static final int MAX_IN_FLIGHT = 4;

    public interface Transport {
        void sendJson(JSONObject obj);
        boolean sendBinary(byte[] data);
        void onTransferNotice(String text);
    }

    private static class IncomingTransfer {
        String id;
        String name;
        String mime;
        long totalSize;
        int totalChunks;
        int receivedChunks;
        long receivedBytes;
        OutputStream out;
        Uri mediaUri;
        File legacyFile;
        String savedLabel;
    }

    private static class OutgoingTransfer {
        String id;
        final CountDownLatch acceptLatch = new CountDownLatch(1);
        final Semaphore window = new Semaphore(MAX_IN_FLIGHT);
        volatile boolean cancelled = false;
    }

    private final Context context;
    private final Transport transport;
    private final Map<String, IncomingTransfer> incomingMap = new ConcurrentHashMap<>();
    private final Map<String, OutgoingTransfer> outgoingMap = new ConcurrentHashMap<>();

    public FileTransferHelper(Context context, Transport transport) {
        this.context = context.getApplicationContext();
        this.transport = transport;
    }

    public boolean handleJson(JSONObject msg) {
        String type = msg.optString("type", "");
        if ("file_offer".equals(type)) {
            handleFileOffer(msg);
            return true;
        }
        if ("file_accept".equals(type)) {
            OutgoingTransfer out = outgoingMap.get(msg.optString("transferId", ""));
            if (out != null) out.acceptLatch.countDown();
            return true;
        }
        if ("file_chunk_ack".equals(type)) {
            OutgoingTransfer out = outgoingMap.get(msg.optString("transferId", ""));
            if (out != null) out.window.release();
            return true;
        }
        if ("file_complete".equals(type)) {
            finalizeIncoming(msg.optString("transferId", ""));
            return true;
        }
        if ("file_cancel".equals(type)) {
            String tid = msg.optString("transferId", "");
            OutgoingTransfer out = outgoingMap.remove(tid);
            if (out != null) {
                out.cancelled = true;
                out.acceptLatch.countDown();
                out.window.release(16);
            }
            cancelIncoming(tid);
            return true;
        }
        return false;
    }

    private void handleFileOffer(JSONObject msg) {
        String id = msg.optString("transferId", "");
        String rawName = msg.optString("name", "file_" + System.currentTimeMillis());
        String name = rawName.replaceAll("[\\\\/:*?\"<>|]", "_");
        long size = msg.optLong("size", 0);
        String mime = msg.optString("mime", "application/octet-stream");
        int totalChunks = Math.max(1, msg.optInt("totalChunks", 1));

        IncomingTransfer tr = new IncomingTransfer();
        tr.id = id;
        tr.name = name;
        tr.mime = mime;
        tr.totalSize = size;
        tr.totalChunks = totalChunks;

        try {
            openDestination(tr);
            incomingMap.put(id, tr);
            transport.onTransferNotice("📥 လက်ခံနေသည်: " + name);

            JSONObject acc = new JSONObject();
            acc.put("type", "file_accept");
            acc.put("transferId", id);
            transport.sendJson(acc);
        } catch (Exception e) {
            transport.onTransferNotice("❌ ဖိုင်သိမ်း၍မရပါ: " + e.getMessage());
            try {
                JSONObject cancel = new JSONObject();
                cancel.put("type", "file_cancel");
                cancel.put("transferId", id);
                cancel.put("reason", e.getMessage());
                transport.sendJson(cancel);
            } catch (Exception ignored) {}
        }
    }

    private void openDestination(IncomingTransfer tr) throws Exception {
        String lower = tr.name.toLowerCase();
        boolean isImage = tr.mime.startsWith("image/") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp") || lower.endsWith(".gif");
        boolean isVideo = tr.mime.startsWith("video/") || lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".mov") || lower.endsWith(".webm");

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver cr = context.getContentResolver();
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, tr.name);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, tr.mime);
            cv.put(MediaStore.MediaColumns.IS_PENDING, 1);

            Uri collection;
            String relPath;
            if (isImage) {
                collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
                relPath = Environment.DIRECTORY_PICTURES + "/MYM-PC-Remote";
            } else if (isVideo) {
                collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
                relPath = Environment.DIRECTORY_MOVIES + "/MYM-PC-Remote";
            } else {
                collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
                relPath = Environment.DIRECTORY_DOWNLOADS + "/MYM-PC-Remote";
            }
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, relPath);
            Uri uri = cr.insert(collection, cv);
            if (uri == null) {
                throw new Exception("MediaStore insert returned null");
            }
            OutputStream os = cr.openOutputStream(uri);
            if (os == null) {
                throw new Exception("Cannot open MediaStore stream");
            }
            tr.mediaUri = uri;
            tr.out = os;
            tr.savedLabel = relPath + "/" + tr.name;
        } else {
            File baseDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            File dir = new File(baseDir, "MYM-PC-Remote");
            if (!dir.exists() && !dir.mkdirs()) {
                dir = new File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "MYM-PC-Remote");
                dir.mkdirs();
            }
            File f = new File(dir, tr.name);
            tr.legacyFile = f;
            tr.out = new FileOutputStream(f);
            tr.savedLabel = f.getAbsolutePath();
        }
    }

    public boolean handleBinaryChunk(byte[] data) {
        if (data == null || data.length < 7 || data[0] != 0x02) return false;
        int idLen = data[1] & 0xFF;
        if (data.length < 2 + idLen + 4) return true;
        String tid = new String(data, 2, idLen, StandardCharsets.UTF_8);
        int off = 2 + idLen;
        int index = ((data[off] & 0xFF) << 24)
                | ((data[off + 1] & 0xFF) << 16)
                | ((data[off + 2] & 0xFF) << 8)
                | (data[off + 3] & 0xFF);
        int payloadOff = off + 4;
        int payloadLen = data.length - payloadOff;

        IncomingTransfer tr = incomingMap.get(tid);
        if (tr == null) return true;

        try {
            synchronized (tr) {
                if (tr.out != null && payloadLen > 0) {
                    tr.out.write(data, payloadOff, payloadLen);
                }
                tr.receivedChunks++;
                tr.receivedBytes += payloadLen;
            }
            JSONObject ack = new JSONObject();
            ack.put("type", "file_chunk_ack");
            ack.put("transferId", tid);
            ack.put("index", index);
            transport.sendJson(ack);

            if (tr.receivedChunks >= tr.totalChunks) {
                finalizeIncoming(tid);
            }
        } catch (Exception e) {
            cancelIncoming(tid);
        }
        return true;
    }

    private void finalizeIncoming(String tid) {
        IncomingTransfer tr = incomingMap.remove(tid);
        if (tr == null) return;
        try {
            if (tr.out != null) {
                tr.out.flush();
                tr.out.close();
                tr.out = null;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && tr.mediaUri != null) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                context.getContentResolver().update(tr.mediaUri, done, null, null);
            } else if (tr.legacyFile != null) {
                MediaScannerConnection.scanFile(context, new String[]{tr.legacyFile.getAbsolutePath()}, null, null);
            }
            transport.onTransferNotice("✅ သိမ်းပြီး: " + tr.name);
            JSONObject complete = new JSONObject();
            complete.put("type", "file_complete");
            complete.put("transferId", tid);
            complete.put("savedPath", tr.savedLabel);
            transport.sendJson(complete);
        } catch (Exception ignored) {}
    }

    private void cancelIncoming(String tid) {
        IncomingTransfer tr = incomingMap.remove(tid);
        if (tr == null) return;
        try {
            if (tr.out != null) tr.out.close();
        } catch (Exception ignored) {}
    }

    public void sendUrisToPc(final List<Uri> uris) {
        if (uris == null || uris.isEmpty()) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                for (Uri uri : uris) {
                    sendSingleUri(uri);
                }
            }
        }, "MYM-FileSender").start();
    }

    private void sendSingleUri(Uri uri) {
        ContentResolver cr = context.getContentResolver();
        String name = "file_" + System.currentTimeMillis();
        long size = 0;
        String mime = cr.getType(uri);
        if (mime == null || mime.isEmpty()) mime = "application/octet-stream";

        Cursor cursor = null;
        try {
            cursor = cr.query(uri, null, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (nameIdx >= 0) {
                    String n = cursor.getString(nameIdx);
                    if (n != null && !n.isEmpty()) name = n;
                }
                if (sizeIdx >= 0) {
                    size = cursor.getLong(sizeIdx);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }

        if (size <= 0) {
            // Measure stream if provider didn't report size
            try (InputStream probe = cr.openInputStream(uri)) {
                if (probe != null) {
                    byte[] tmp = new byte[16384];
                    int r;
                    while ((r = probe.read(tmp)) != -1) size += r;
                }
            } catch (Exception ignored) {}
        }

        int totalChunks = (int) Math.max(1, (size + CHUNK_SIZE - 1) / CHUNK_SIZE);
        String tid = "m" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        OutgoingTransfer out = new OutgoingTransfer();
        out.id = tid;
        outgoingMap.put(tid, out);

        try {
            transport.onTransferNotice("📤 PC သို့ ပို့နေသည်: " + name);
            JSONObject offer = new JSONObject();
            offer.put("type", "file_offer");
            offer.put("transferId", tid);
            offer.put("name", name);
            offer.put("size", size);
            offer.put("mime", mime);
            offer.put("totalChunks", totalChunks);
            offer.put("chunkSize", CHUNK_SIZE);
            transport.sendJson(offer);

            if (!out.acceptLatch.await(15, TimeUnit.SECONDS) || out.cancelled) {
                outgoingMap.remove(tid);
                transport.onTransferNotice("❌ PC မှ လက်ခံမှု မရပါ: " + name);
                return;
            }

            byte[] idBytes = tid.getBytes(StandardCharsets.UTF_8);
            byte[] readBuf = new byte[CHUNK_SIZE];
            int chunkIdx = 0;

            try (InputStream in = cr.openInputStream(uri)) {
                if (in == null) throw new Exception("Cannot read selected file");
                while (!out.cancelled) {
                    int filled = 0;
                    while (filled < CHUNK_SIZE) {
                        int n = in.read(readBuf, filled, CHUNK_SIZE - filled);
                        if (n == -1) break;
                        filled += n;
                    }
                    if (filled == 0) {
                        if (chunkIdx == 0) {
                            // Empty 0-byte file still sends 1 empty chunk
                            out.window.acquire();
                            byte[] frame = buildChunkFrame(idBytes, 0, readBuf, 0);
                            transport.sendBinary(frame);
                            chunkIdx = 1;
                        }
                        break;
                    }
                    if (!out.window.tryAcquire(20, TimeUnit.SECONDS)) {
                        throw new Exception("ACK timeout");
                    }
                    if (out.cancelled) break;
                    byte[] frame = buildChunkFrame(idBytes, chunkIdx, readBuf, filled);
                    if (!transport.sendBinary(frame)) {
                        throw new Exception("Socket closed");
                    }
                    chunkIdx++;
                }
            }

            if (!out.cancelled) {
                JSONObject comp = new JSONObject();
                comp.put("type", "file_complete");
                comp.put("transferId", tid);
                transport.sendJson(comp);
                transport.onTransferNotice("✅ PC သို့ ပို့ပြီးပါပြီ: " + name);
            }
        } catch (Exception e) {
            transport.onTransferNotice("❌ ဖိုင်ပို့မှု မအောင်မြင်ပါ: " + name);
        } finally {
            outgoingMap.remove(tid);
        }
    }

    private static byte[] buildChunkFrame(byte[] idBytes, int chunkIdx, byte[] payload, int len) {
        byte[] frame = new byte[2 + idBytes.length + 4 + len];
        frame[0] = 0x02;
        frame[1] = (byte) idBytes.length;
        System.arraycopy(idBytes, 0, frame, 2, idBytes.length);
        int off = 2 + idBytes.length;
        frame[off] = (byte) ((chunkIdx >> 24) & 0xFF);
        frame[off + 1] = (byte) ((chunkIdx >> 16) & 0xFF);
        frame[off + 2] = (byte) ((chunkIdx >> 8) & 0xFF);
        frame[off + 3] = (byte) (chunkIdx & 0xFF);
        if (len > 0) {
            System.arraycopy(payload, 0, frame, off + 4, len);
        }
        return frame;
    }

    public void cancelAll() {
        for (OutgoingTransfer out : outgoingMap.values()) {
            out.cancelled = true;
            out.acceptLatch.countDown();
            out.window.release(16);
        }
        outgoingMap.clear();
        for (String tid : incomingMap.keySet()) {
            cancelIncoming(tid);
        }
    }
}
