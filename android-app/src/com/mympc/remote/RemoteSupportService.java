package com.mympc.remote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

public class RemoteSupportService extends Service {
    public static final String ACTION_START = "com.mympc.remote.ACTION_START";
    public static final String ACTION_STOP = "com.mympc.remote.ACTION_STOP";
    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_RESULT_DATA = "result_data";

    private static final String CHANNEL_ID = "mym_pc_remote_channel";
    private static final int NOTIF_ID = 1001;

    public interface StateListener {
        void onStateChanged(String status, boolean online, boolean sessionActive, String activeTech, String pendingTech);
        void onTransferStatus(String message);
    }

    private static volatile RemoteSupportService instance;
    private static volatile StateListener listener;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private HandlerThread captureThread;
    private Handler captureHandler;

    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private FileTransferHelper fileTransferHelper;

    private WebSocketClient wsClient;
    private volatile boolean running = false;
    private volatile boolean relayConnected = false;
    private volatile boolean sessionActive = false;
    private volatile String activeTechName = null;
    private volatile String pendingTechName = null;
    private volatile String currentStatus = "ရပ်ထားပါသည် (Stopped)";

    private volatile int streamQuality = 55;
    private volatile int streamFps = 10;
    private volatile float streamScale = 0.55f;

    private int captureWidth = 0;
    private int captureHeight = 0;
    private int realScreenW = 1080;
    private int realScreenH = 1920;
    private int screenDensity = 420;

    private volatile long lastFrameSentMs = 0;
    private volatile byte[] lastJpegFrame = null;
    private final AtomicBoolean encoding = new AtomicBoolean(false);
    private int reconnectDelayMs = 3000;

    private final Runnable reconnectRunnable = new Runnable() {
        @Override
        public void run() {
            if (running && !relayConnected) {
                connectWebSocket();
            }
        }
    };

    private final Runnable heartbeatRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            WebSocketClient client = wsClient;
            if (client != null && client.isOpen()) {
                try {
                    JSONObject ping = new JSONObject();
                    ping.put("type", "ping");
                    ping.put("ts", System.currentTimeMillis());
                    client.sendText(ping.toString());
                } catch (Exception ignored) {}
            }
            mainHandler.postDelayed(this, 20000);
        }
    };

    public static RemoteSupportService getInstance() {
        return instance;
    }

    public static boolean isRunning() {
        return instance != null && instance.running;
    }

    public boolean isSessionActive() {
        return sessionActive;
    }

    public static void setStateListener(StateListener l) {
        listener = l;
        RemoteSupportService svc = instance;
        if (svc != null && l != null) {
            svc.emitState();
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createNotificationChannel();
        captureThread = new HandlerThread("MYM-ScreenCapture");
        captureThread.start();
        captureHandler = new Handler(captureThread.getLooper());

        fileTransferHelper = new FileTransferHelper(this, new FileTransferHelper.Transport() {
            @Override
            public void sendJson(JSONObject obj) {
                RemoteSupportService.this.sendJson(obj);
            }

            @Override
            public boolean sendBinary(byte[] data) {
                WebSocketClient client = wsClient;
                return client != null && client.isOpen() && client.sendBinary(data);
            }

            @Override
            public void onTransferNotice(final String text) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        Toast.makeText(RemoteSupportService.this, text, Toast.LENGTH_SHORT).show();
                        StateListener l = listener;
                        if (l != null) l.onTransferStatus(text);
                    }
                });
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        String action = intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopSessionAndService();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
            Intent resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            if (resultData == null) {
                stopSelf();
                return START_NOT_STICKY;
            }
            startForegroundCompat("အင်တာနက် Relay Server သို့ ချိတ်ဆက်နေသည်...");
            running = true;
            initMediaProjection(resultCode, resultData);
            connectWebSocket();
            mainHandler.removeCallbacks(heartbeatRunnable);
            mainHandler.postDelayed(heartbeatRunnable, 20000);
            emitState();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (running && mediaProjection != null) {
            captureHandler.post(new Runnable() {
                @Override
                public void run() {
                    int[] sz = DeviceInfoHelper.getRealScreenSize(RemoteSupportService.this);
                    if (sz[0] != realScreenW || sz[1] != realScreenH) {
                        setupVirtualDisplay();
                        notifyStatusChanged();
                    }
                }
            });
        }
    }

    public void sendFilesToPc(List<Uri> uris) {
        if (!sessionActive) {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    Toast.makeText(RemoteSupportService.this, "PC နှင့် အရင်ချိတ်ဆက်ထားရန် လိုအပ်ပါသည်", Toast.LENGTH_SHORT).show();
                }
            });
            return;
        }
        fileTransferHelper.sendUrisToPc(uris);
    }

    private void initMediaProjection(int resultCode, Intent resultData) {
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) return;
        mediaProjection = mpm.getMediaProjection(resultCode, resultData);
        if (mediaProjection == null) {
            stopSessionAndService();
            return;
        }
        mediaProjection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        stopSessionAndService();
                    }
                });
            }
        }, captureHandler);
        setupVirtualDisplay();
    }

    private void setupVirtualDisplay() {
        releaseVirtualDisplay();
        if (mediaProjection == null) return;

        int[] sz = DeviceInfoHelper.getRealScreenSize(this);
        realScreenW = sz[0];
        realScreenH = sz[1];
        screenDensity = sz[2];

        float scale = Math.max(0.30f, Math.min(0.85f, streamScale));
        int maxDim = Math.max(realScreenW, realScreenH);
        if (maxDim * scale > 960) {
            scale = 960f / maxDim;
        }

        captureWidth = Math.max(180, ((int) (realScreenW * scale)) & ~1);
        captureHeight = Math.max(180, ((int) (realScreenH * scale)) & ~1);

        imageReader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2);
        imageReader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            @Override
            public void onImageAvailable(ImageReader reader) {
                processLatestImage(reader);
            }
        }, captureHandler);

        virtualDisplay = mediaProjection.createVirtualDisplay(
                "MYM-PC-Remote-Display",
                captureWidth,
                captureHeight,
                screenDensity,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.getSurface(),
                null,
                captureHandler
        );
    }

    private void releaseVirtualDisplay() {
        if (virtualDisplay != null) {
            try { virtualDisplay.release(); } catch (Throwable ignored) {}
            virtualDisplay = null;
        }
        if (imageReader != null) {
            try { imageReader.setOnImageAvailableListener(null, null); } catch (Throwable ignored) {}
            try { imageReader.close(); } catch (Throwable ignored) {}
            imageReader = null;
        }
    }

    private void processLatestImage(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) return;

            if (!sessionActive) return;
            WebSocketClient client = wsClient;
            if (client == null || !client.isOpen()) return;

            long now = System.currentTimeMillis();
            long minInterval = Math.max(50, 1000L / Math.max(1, streamFps));
            if (now - lastFrameSentMs < minInterval) return;
            if (!encoding.compareAndSet(false, true)) return;

            try {
                Image.Plane[] planes = image.getPlanes();
                if (planes == null || planes.length == 0) return;
                ByteBuffer buffer = planes[0].getBuffer();
                int pixelStride = planes[0].getPixelStride();
                int rowStride = planes[0].getRowStride();
                int rowPadding = rowStride - pixelStride * captureWidth;

                int paddedWidth = captureWidth + (rowPadding / pixelStride);
                Bitmap rawBmp = Bitmap.createBitmap(paddedWidth, captureHeight, Bitmap.Config.ARGB_8888);
                rawBmp.copyPixelsFromBuffer(buffer);

                Bitmap finalBmp = rawBmp;
                if (paddedWidth != captureWidth) {
                    finalBmp = Bitmap.createBitmap(rawBmp, 0, 0, captureWidth, captureHeight);
                    rawBmp.recycle();
                }

                ByteArrayOutputStream baos = new ByteArrayOutputStream(32768);
                baos.write(0x01); // v2 Screen Frame prefix
                finalBmp.compress(Bitmap.CompressFormat.JPEG, streamQuality, baos);
                finalBmp.recycle();

                byte[] frame = baos.toByteArray();
                lastJpegFrame = frame;
                lastFrameSentMs = System.currentTimeMillis();
                client.sendBinary(frame);
            } finally {
                encoding.set(false);
            }
        } catch (Throwable ignored) {
            encoding.set(false);
        } finally {
            if (image != null) {
                try { image.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private void connectWebSocket() {
        if (!running) return;
        if (wsClient != null) {
            wsClient.close();
            wsClient = null;
        }

        String baseUrl = Config.getServerUrl(this);
        String wsUrl = baseUrl.replaceFirst("^https://", "wss://")
                .replaceFirst("^http://", "ws://") + "/ws?role=device";

        currentStatus = "Server သို့ ချိတ်ဆက်နေသည်...";
        emitState();

        wsClient = new WebSocketClient(wsUrl, new WebSocketClient.Listener() {
            @Override
            public void onOpen() {
                relayConnected = true;
                reconnectDelayMs = 3000;
                currentStatus = "အဆင်သင့်ဖြစ်ပါပြီ (PC စောင့်ဆိုင်းနေသည်)";
                registerDevice();
                updateNotification("အဆင်သင့်ဖြစ်ပါပြီ • ID: " + Config.formatDeviceId(Config.getDeviceId(RemoteSupportService.this)));
                emitState();
            }

            @Override
            public void onText(String text) {
                handleServerMessage(text);
            }

            @Override
            public void onBinary(byte[] data) {
                if (sessionActive && fileTransferHelper != null) {
                    fileTransferHelper.handleBinaryChunk(data);
                }
            }

            @Override
            public void onClose(String reason) {
                relayConnected = false;
                sessionActive = false;
                activeTechName = null;
                pendingTechName = null;
                if (fileTransferHelper != null) fileTransferHelper.cancelAll();
                if (running) {
                    currentStatus = "အင်တာနက် ပြန်လည်ချိတ်ဆက်နေသည်...";
                    updateNotification("အင်တာနက် ပြန်လည်ချိတ်ဆက်နေသည်...");
                    emitState();
                    mainHandler.removeCallbacks(reconnectRunnable);
                    mainHandler.postDelayed(reconnectRunnable, reconnectDelayMs);
                    reconnectDelayMs = Math.min(12000, reconnectDelayMs + 2000);
                }
            }

            @Override
            public void onError(String message) {
                currentStatus = "ချိတ်ဆက်မှု အမှား: " + message;
                emitState();
            }
        });
        wsClient.connect();
    }

    private void registerDevice() {
        try {
            int[] sz = DeviceInfoHelper.getRealScreenSize(this);
            int[] batt = DeviceInfoHelper.getBatteryState(this);
            JSONObject reg = new JSONObject();
            reg.put("type", "register");
            reg.put("deviceType", "android");
            reg.put("deviceId", Config.getDeviceId(this));
            reg.put("pin", Config.getPin(this));
            reg.put("requireApproval", Config.isRequireApproval(this));
            reg.put("deviceName", DeviceInfoHelper.getDeviceDisplayName());
            reg.put("androidVersion", Build.VERSION.RELEASE);
            reg.put("osVersion", "Android " + Build.VERSION.RELEASE);
            reg.put("sdkInt", Build.VERSION.SDK_INT);
            reg.put("screenWidth", sz[0]);
            reg.put("screenHeight", sz[1]);
            reg.put("battery", batt[0]);
            reg.put("charging", batt[1] == 1);
            reg.put("accessibilityEnabled", RemoteAccessibilityService.isRunning());
            reg.put("projectionActive", mediaProjection != null);
            reg.put("supportsFileTransfer", true);
            sendJson(reg);
        } catch (Exception ignored) {}
    }

    public void syncPinAndSettings() {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "update_pin");
            obj.put("pin", Config.getPin(this));
            obj.put("requireApproval", Config.isRequireApproval(this));
            sendJson(obj);
        } catch (Exception ignored) {}
    }

    public void notifyStatusChanged() {
        try {
            int[] sz = DeviceInfoHelper.getRealScreenSize(this);
            int[] batt = DeviceInfoHelper.getBatteryState(this);
            JSONObject obj = new JSONObject();
            obj.put("type", "status_update");
            obj.put("screenWidth", sz[0]);
            obj.put("screenHeight", sz[1]);
            obj.put("battery", batt[0]);
            obj.put("charging", batt[1] == 1);
            obj.put("accessibilityEnabled", RemoteAccessibilityService.isRunning());
            obj.put("projectionActive", mediaProjection != null);
            sendJson(obj);
        } catch (Exception ignored) {}
    }

    public void respondToApproval(boolean accepted) {
        String tech = pendingTechName;
        pendingTechName = null;
        try {
            JSONObject resp = new JSONObject();
            resp.put("type", "approval_response");
            resp.put("accepted", accepted);
            sendJson(resp);
        } catch (Exception ignored) {}

        if (accepted) {
            sessionActive = true;
            activeTechName = tech != null ? tech : "MYM-PC Support";
            currentStatus = "LIVE — " + activeTechName + " ချိတ်ဆက်ထားသည်";
            updateNotification("LIVE: " + activeTechName + " ချိတ်ဆက်ထားသည် (ရပ်ရန် နှိပ်ပါ)");
            sendLastFrameSoon();
        } else {
            sessionActive = false;
            activeTechName = null;
            currentStatus = "အဆင်သင့်ဖြစ်ပါပြီ (PC စောင့်ဆိုင်းနေသည်)";
        }
        emitState();
    }

    private void sendLastFrameSoon() {
        captureHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                byte[] frame = lastJpegFrame;
                WebSocketClient client = wsClient;
                if (sessionActive && frame != null && client != null && client.isOpen()) {
                    client.sendBinary(frame);
                }
            }
        }, 120);
    }

    private void handleServerMessage(String text) {
        try {
            JSONObject msg = new JSONObject(text);
            String type = msg.optString("type", "");

            if ("control_request".equals(type)) {
                final String tech = msg.optString("technicianName", "MYM-PC Support");
                pendingTechName = tech;
                currentStatus = tech + " မှ ချိတ်ဆက်ခွင့် တောင်းဆိုနေသည်...";
                updateNotification(tech + " မှ ချိတ်ဆက်ခွင့် တောင်းနေသည်!");
                emitState();
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        Intent i = new Intent(RemoteSupportService.this, MainActivity.class);
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                        i.putExtra("pending_tech", tech);
                        startActivity(i);
                    }
                });
                return;
            }

            if ("session_started".equals(type)) {
                activeTechName = msg.optString("technicianName", "MYM-PC Support");
                pendingTechName = null;
                sessionActive = true;
                currentStatus = "LIVE — " + activeTechName + " ချိတ်ဆက်ထားသည်";
                updateNotification("LIVE: " + activeTechName + " ချိတ်ဆက်ထားသည်");
                emitState();
                sendLastFrameSoon();
                return;
            }

            if ("session_ended".equals(type)) {
                sessionActive = false;
                activeTechName = null;
                pendingTechName = null;
                if (fileTransferHelper != null) fileTransferHelper.cancelAll();
                currentStatus = "အဆင်သင့်ဖြစ်ပါပြီ (PC ဖြတ်တောက်သွားပါသည်)";
                updateNotification("အဆင်သင့်ဖြစ်ပါပြီ • ID: " + Config.formatDeviceId(Config.getDeviceId(this)));
                emitState();
                return;
            }

            if (!sessionActive) return;

            if (fileTransferHelper != null && fileTransferHelper.handleJson(msg)) {
                return;
            }

            if ("request_phone_file_picker".equals(type)) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        Intent i = new Intent(RemoteSupportService.this, MainActivity.class);
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                        i.putExtra("open_file_picker", true);
                        startActivity(i);
                    }
                });
                return;
            }

            RemoteAccessibilityService acc = RemoteAccessibilityService.getInstance();

            switch (type) {
                case "tap":
                    if (acc != null) acc.performTap((float) msg.optDouble("x", 0.5), (float) msg.optDouble("y", 0.5));
                    else sendToastToPc("ဖုန်းတွင် Accessibility Permission မဖွင့်ရသေးပါ");
                    break;
                case "long_press":
                    if (acc != null) acc.performLongPress((float) msg.optDouble("x", 0.5), (float) msg.optDouble("y", 0.5), msg.optInt("duration", 600));
                    else sendToastToPc("ဖုန်းတွင် Accessibility Permission မဖွင့်ရသေးပါ");
                    break;
                case "swipe":
                    if (acc != null) acc.performSwipe(
                            (float) msg.optDouble("x1", 0.5), (float) msg.optDouble("y1", 0.6),
                            (float) msg.optDouble("x2", 0.5), (float) msg.optDouble("y2", 0.3),
                            msg.optInt("duration", 250));
                    else sendToastToPc("ဖုန်းတွင် Accessibility Permission မဖွင့်ရသေးပါ");
                    break;
                case "global_action":
                    if (acc != null) acc.performActionByName(msg.optString("action", ""));
                    else sendToastToPc("ဖုန်းတွင် Accessibility Permission မဖွင့်ရသေးပါ");
                    break;
                case "type_text": {
                    final String txt = msg.optString("text", "");
                    if (acc != null) acc.typeText(txt);
                    else setClipboardOnMain(txt);
                    break;
                }
                case "clipboard_set":
                    setClipboardOnMain(msg.optString("text", ""));
                    break;
                case "clipboard_get":
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            String clipText = "";
                            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                            if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null && cm.getPrimaryClip().getItemCount() > 0) {
                                CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(RemoteSupportService.this);
                                if (cs != null) clipText = cs.toString();
                            }
                            try {
                                JSONObject out = new JSONObject();
                                out.put("type", "clipboard_data");
                                out.put("text", clipText);
                                sendJson(out);
                            } catch (Exception ignored) {}
                        }
                    });
                    break;
                case "set_stream_config": {
                    int q = msg.optInt("quality", streamQuality);
                    int fps = msg.optInt("fps", streamFps);
                    float sc = (float) msg.optDouble("scale", streamScale);
                    streamQuality = Math.max(25, Math.min(90, q));
                    streamFps = Math.max(2, Math.min(20, fps));
                    final boolean scaleChanged = Math.abs(sc - streamScale) > 0.03f;
                    streamScale = Math.max(0.30f, Math.min(0.85f, sc));
                    if (scaleChanged) {
                        captureHandler.post(new Runnable() {
                            @Override
                            public void run() { setupVirtualDisplay(); }
                        });
                    }
                    break;
                }
                case "request_frame":
                    sendLastFrameSoon();
                    break;
                case "get_device_info":
                    sendJson(DeviceInfoHelper.buildDeviceInfoJson(this));
                    break;
                case "get_installed_apps":
                    new Thread(new Runnable() {
                        @Override
                        public void run() { sendJson(DeviceInfoHelper.buildInstalledAppsJson(RemoteSupportService.this)); }
                    }).start();
                    break;
                case "launch_app": {
                    String pkg = msg.optString("pkg", "");
                    boolean ok = DeviceInfoHelper.launchApp(this, pkg);
                    sendToastToPc(ok ? "App ဖွင့်ပြီးပါပြီ" : "App ဖွင့်၍မရပါ");
                    break;
                }
                case "open_app_settings":
                    DeviceInfoHelper.openAppSettings(this, msg.optString("pkg", ""));
                    break;
                case "latency_ping": {
                    JSONObject pong = new JSONObject();
                    pong.put("type", "latency_pong");
                    pong.put("ts", msg.optLong("ts", System.currentTimeMillis()));
                    sendJson(pong);
                    break;
                }
            }
        } catch (Exception ignored) {}
    }

    private void setClipboardOnMain(final String text) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("MYM-PC Remote", text));
                    Toast.makeText(RemoteSupportService.this, "Clipboard ကူးထည့်ပြီးပါပြီ", Toast.LENGTH_SHORT).show();
                }
            }
        });
    }

    private void sendToastToPc(String message) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "toast");
            obj.put("message", message);
            sendJson(obj);
        } catch (Exception ignored) {}
    }

    private void sendJson(final JSONObject obj) {
        final WebSocketClient client = wsClient;
        if (client == null || !client.isOpen()) return;
        new Thread(new Runnable() {
            @Override
            public void run() { client.sendText(obj.toString()); }
        }).start();
    }

    public void stopSessionAndService() {
        running = false;
        mainHandler.removeCallbacks(reconnectRunnable);
        mainHandler.removeCallbacks(heartbeatRunnable);
        if (fileTransferHelper != null) fileTransferHelper.cancelAll();

        if (wsClient != null) {
            try {
                JSONObject end = new JSONObject();
                end.put("type", "end_session");
                wsClient.sendText(end.toString());
            } catch (Exception ignored) {}
            wsClient.close();
            wsClient = null;
        }

        relayConnected = false;
        sessionActive = false;
        activeTechName = null;
        pendingTechName = null;
        currentStatus = "ရပ်ထားပါသည် (Stopped)";

        releaseVirtualDisplay();
        if (mediaProjection != null) {
            try { mediaProjection.stop(); } catch (Throwable ignored) {}
            mediaProjection = null;
        }

        emitState();
        stopForeground(true);
        stopSelf();
    }

    private void emitState() {
        final StateListener l = listener;
        if (l == null) return;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                l.onStateChanged(currentStatus, relayConnected, sessionActive, activeTechName, pendingTechName);
            }
        });
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "MYM-PC Remote Support", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Active remote support & file transfer notification");
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int piFlags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                ? (PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent contentPi = PendingIntent.getActivity(this, 0, openIntent, piFlags);

        Intent stopIntent = new Intent(this, RemoteSupportService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stopIntent, piFlags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        return builder
                .setContentTitle("MYM-PC Remote Support v2.0")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setOngoing(true)
                .setContentIntent(contentPi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "ရပ်မည် (STOP)", stopPi)
                .build();
    }

    private void startForegroundCompat(String text) {
        Notification notif = buildNotification(text);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIF_ID, notif);
        }
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(text));
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        running = false;
        mainHandler.removeCallbacksAndMessages(null);
        if (fileTransferHelper != null) fileTransferHelper.cancelAll();
        releaseVirtualDisplay();
        if (mediaProjection != null) {
            try { mediaProjection.stop(); } catch (Throwable ignored) {}
            mediaProjection = null;
        }
        if (wsClient != null) {
            wsClient.close();
            wsClient = null;
        }
        if (captureThread != null) captureThread.quitSafely();
        if (instance == this) instance = null;
    }
}
