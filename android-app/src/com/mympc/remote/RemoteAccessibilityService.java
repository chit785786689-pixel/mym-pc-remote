package com.mympc.remote;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Path;
import android.os.Build;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

public class RemoteAccessibilityService extends AccessibilityService {
    private static volatile RemoteAccessibilityService instance;

    public static boolean isRunning() {
        return instance != null;
    }

    public static RemoteAccessibilityService getInstance() {
        return instance;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        RemoteSupportService svc = RemoteSupportService.getInstance();
        if (svc != null) {
            svc.notifyStatusChanged();
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Used strictly for on-demand remote support gestures & text input
    }

    @Override
    public void onInterrupt() {
        // No-op
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (instance == this) {
            instance = null;
        }
        RemoteSupportService svc = RemoteSupportService.getInstance();
        if (svc != null) {
            svc.notifyStatusChanged();
        }
    }

    private int[] getScreenSize() {
        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (wm != null && wm.getDefaultDisplay() != null) {
            wm.getDefaultDisplay().getRealMetrics(dm);
            return new int[]{Math.max(1, dm.widthPixels), Math.max(1, dm.heightPixels)};
        }
        return new int[]{1080, 1920};
    }

    private float clamp01(float v) {
        return Math.max(0.001f, Math.min(0.999f, v));
    }

    public void performTap(float nx, float ny) {
        int[] sz = getScreenSize();
        float x = clamp01(nx) * sz[0];
        float y = clamp01(ny) * sz[1];
        Path p = new Path();
        p.moveTo(x, y);
        GestureDescription.Builder b = new GestureDescription.Builder();
        b.addStroke(new GestureDescription.StrokeDescription(p, 0, 55));
        dispatchGesture(b.build(), null, null);
    }

    public void performLongPress(float nx, float ny, int durationMs) {
        int[] sz = getScreenSize();
        float x = clamp01(nx) * sz[0];
        float y = clamp01(ny) * sz[1];
        int dur = Math.max(450, Math.min(2000, durationMs));
        Path p = new Path();
        p.moveTo(x, y);
        GestureDescription.Builder b = new GestureDescription.Builder();
        b.addStroke(new GestureDescription.StrokeDescription(p, 0, dur));
        dispatchGesture(b.build(), null, null);
    }

    public void performSwipe(float nx1, float ny1, float nx2, float ny2, int durationMs) {
        int[] sz = getScreenSize();
        float x1 = clamp01(nx1) * sz[0];
        float y1 = clamp01(ny1) * sz[1];
        float x2 = clamp01(nx2) * sz[0];
        float y2 = clamp01(ny2) * sz[1];
        int dur = Math.max(80, Math.min(1200, durationMs));
        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        GestureDescription.Builder b = new GestureDescription.Builder();
        b.addStroke(new GestureDescription.StrokeDescription(p, 0, dur));
        dispatchGesture(b.build(), null, null);
    }

    public boolean performActionByName(String action) {
        if (action == null) return false;
        switch (action) {
            case "back":
                return performGlobalAction(GLOBAL_ACTION_BACK);
            case "home":
                return performGlobalAction(GLOBAL_ACTION_HOME);
            case "recents":
                return performGlobalAction(GLOBAL_ACTION_RECENTS);
            case "notifications":
                return performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS);
            case "quick_settings":
                return performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS);
            case "power_dialog":
                return performGlobalAction(GLOBAL_ACTION_POWER_DIALOG);
            case "lock_screen":
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    return performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
                }
                return false;
            default:
                return false;
        }
    }

    public boolean typeText(String text) {
        if (text == null) return false;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        AccessibilityNodeInfo target = null;
        if (root != null) {
            target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (target == null) {
                target = findFirstEditable(root);
            }
        }
        if (target != null) {
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            boolean ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            if (!ok) {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("MYM-PC Remote", text));
                    ok = target.performAction(AccessibilityNodeInfo.ACTION_PASTE);
                }
            }
            target.recycle();
            if (root != null) root.recycle();
            return ok;
        }
        if (root != null) root.recycle();
        // Fallback: copy to clipboard so user can paste
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("MYM-PC Remote", text));
        }
        return false;
    }

    private AccessibilityNodeInfo findFirstEditable(AccessibilityNodeInfo node) {
        if (node == null) return null;
        if (node.isEditable() && node.isFocusable()) {
            return AccessibilityNodeInfo.obtain(node);
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                AccessibilityNodeInfo found = findFirstEditable(child);
                child.recycle();
                if (found != null) return found;
            }
        }
        return null;
    }
}
