package com.mympc.remote;

import android.content.Context;
import android.content.SharedPreferences;
import java.security.SecureRandom;

public final class Config {
    public static final String DEFAULT_RELAY_URL = "https://mym-pc-remote-854425412677.asia-east1.run.app";
    private static final String PREFS_NAME = "mym_pc_remote_prefs";
    private static final String KEY_SERVER_URL = "server_url";
    private static final String KEY_DEVICE_ID = "device_id";
    private static final String KEY_PIN = "session_pin";
    private static final String KEY_REQUIRE_APPROVAL = "require_approval";

    private static final SecureRandom RNG = new SecureRandom();

    private Config() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static String getServerUrl(Context ctx) {
        String saved = prefs(ctx).getString(KEY_SERVER_URL, "");
        if (saved == null || saved.trim().isEmpty()) {
            return DEFAULT_RELAY_URL;
        }
        return saved.trim().replaceAll("/+$", "");
    }

    public static void setServerUrl(Context ctx, String url) {
        String cleaned = (url == null ? "" : url.trim().replaceAll("/+$", ""));
        prefs(ctx).edit().putString(KEY_SERVER_URL, cleaned).apply();
    }

    public static String getDeviceId(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String id = p.getString(KEY_DEVICE_ID, null);
        if (id == null || id.length() != 9) {
            id = generateDigits(9);
            p.edit().putString(KEY_DEVICE_ID, id).apply();
        }
        return id;
    }

    public static String formatDeviceId(String raw) {
        if (raw == null || raw.length() != 9) return raw == null ? "" : raw;
        return raw.substring(0, 3) + "-" + raw.substring(3, 6) + "-" + raw.substring(6, 9);
    }

    public static String getPin(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String pin = p.getString(KEY_PIN, null);
        if (pin == null || pin.length() != 6) {
            pin = generateDigits(6);
            p.edit().putString(KEY_PIN, pin).apply();
        }
        return pin;
    }

    public static String regeneratePin(Context ctx) {
        String pin = generateDigits(6);
        prefs(ctx).edit().putString(KEY_PIN, pin).apply();
        return pin;
    }

    public static boolean isRequireApproval(Context ctx) {
        return prefs(ctx).getBoolean(KEY_REQUIRE_APPROVAL, true);
    }

    public static void setRequireApproval(Context ctx, boolean require) {
        prefs(ctx).edit().putBoolean(KEY_REQUIRE_APPROVAL, require).apply();
    }

    private static String generateDigits(int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            int digit = (i == 0) ? (1 + RNG.nextInt(9)) : RNG.nextInt(10);
            sb.append(digit);
        }
        return sb.toString();
    }
}
