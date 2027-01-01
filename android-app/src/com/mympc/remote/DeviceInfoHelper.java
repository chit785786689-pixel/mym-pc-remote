package com.mympc.remote;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

public final class DeviceInfoHelper {
    private DeviceInfoHelper() {}

    public static String getDeviceDisplayName() {
        String man = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        String mod = Build.MODEL == null ? "Android" : Build.MODEL.trim();
        if (!man.isEmpty() && !mod.toLowerCase(Locale.US).startsWith(man.toLowerCase(Locale.US))) {
            return capitalize(man) + " " + mod;
        }
        return mod;
    }

    private static String capitalize(String s) {
        if (s.isEmpty()) return s;
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    public static int[] getRealScreenSize(Context ctx) {
        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        if (wm != null && wm.getDefaultDisplay() != null) {
            wm.getDefaultDisplay().getRealMetrics(dm);
            return new int[]{Math.max(1, dm.widthPixels), Math.max(1, dm.heightPixels), dm.densityDpi};
        }
        return new int[]{1080, 1920, 420};
    }

    public static int[] getBatteryState(Context ctx) {
        Intent batt = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (batt == null) return new int[]{-1, 0};
        int level = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        int pct = (level >= 0 && scale > 0) ? (level * 100 / scale) : -1;
        int status = batt.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL;
        return new int[]{pct, charging ? 1 : 0};
    }

    public static String getNetworkType(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return "Unknown";
            Network net = cm.getActiveNetwork();
            if (net == null) return "Offline";
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            if (caps == null) return "Online";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "Wi-Fi";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return "Mobile Data";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "Ethernet";
            return "Online";
        } catch (Throwable t) {
            return "Online";
        }
    }

    public static JSONObject buildDeviceInfoJson(Context ctx) {
        JSONObject obj = new JSONObject();
        try {
            int[] sz = getRealScreenSize(ctx);
            int[] batt = getBatteryState(ctx);
            StatFs stat = new StatFs(Environment.getDataDirectory().getPath());
            long availBytes = stat.getAvailableBytes();
            long totalBytes = stat.getTotalBytes();

            obj.put("type", "device_info");
            obj.put("model", getDeviceDisplayName());
            obj.put("androidVersion", Build.VERSION.RELEASE);
            obj.put("sdkInt", Build.VERSION.SDK_INT);
            obj.put("battery", batt[0]);
            obj.put("charging", batt[1] == 1);
            obj.put("storageFree", formatGB(availBytes));
            obj.put("storageTotal", formatGB(totalBytes));
            obj.put("network", getNetworkType(ctx));
            obj.put("screenWidth", sz[0]);
            obj.put("screenHeight", sz[1]);
        } catch (Exception ignored) {}
        return obj;
    }

    private static String formatGB(long bytes) {
        double gb = bytes / (1024.0 * 1024.0 * 1024.0);
        return String.format(Locale.US, "%.1f GB", gb);
    }

    public static JSONObject buildInstalledAppsJson(Context ctx) {
        JSONObject res = new JSONObject();
        JSONArray arr = new JSONArray();
        try {
            PackageManager pm = ctx.getPackageManager();
            List<PackageInfo> pkgs = pm.getInstalledPackages(0);
            List<JSONObject> list = new ArrayList<>();
            for (PackageInfo pi : pkgs) {
                ApplicationInfo ai = pi.applicationInfo;
                if (ai == null) continue;
                boolean isSystem = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                boolean isUpdatedSystem = (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
                // Include user-installed apps and apps with a launcher icon
                if (isSystem && !isUpdatedSystem && pm.getLaunchIntentForPackage(pi.packageName) == null) {
                    continue;
                }
                JSONObject item = new JSONObject();
                CharSequence label = ai.loadLabel(pm);
                item.put("name", label != null ? label.toString() : pi.packageName);
                item.put("pkg", pi.packageName);
                item.put("version", pi.versionName != null ? pi.versionName : "");
                list.add(item);
            }
            Collections.sort(list, new Comparator<JSONObject>() {
                @Override
                public int compare(JSONObject a, JSONObject b) {
                    return a.optString("name").compareToIgnoreCase(b.optString("name"));
                }
            });
            for (JSONObject item : list) {
                arr.put(item);
            }
            res.put("type", "installed_apps");
            res.put("apps", arr);
        } catch (Exception ignored) {}
        return res;
    }

    public static boolean launchApp(Context ctx, String pkg) {
        try {
            Intent intent = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
            if (intent == null) return false;
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean openAppSettings(Context ctx, String pkg) {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.parse("package:" + pkg));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
