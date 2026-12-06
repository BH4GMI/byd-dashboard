package com.byd.dashcast.privileged;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.graphics.Rect;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.SparseArray;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;

/**
 * 通过 {@link UiAutomation#getWindowsOnAllDisplays()} 读取副屏（display 3）上的实时无障碍控件树，
 * 用于判断目标应用是否完成冷启动加载、是否已在目标页，并直接定位入口控件的屏幕坐标。
 */
final class DisplayInspector {

    private static final String PKG_NETEASE = "com.netease.cloudmusic.iot";
    private static final String ID_NETEASE_HOME_VINYL = "vinyl-track-homepage";
    private static final String ID_NETEASE_TARGET_VINYL = "vinyl-track-vinyl";

    private HandlerThread thread;
    private UiAutomation ui;

    synchronized int[] inspect(int displayId, String packageName, int width, int height) {
        if (!PKG_NETEASE.equals(packageName)) {
            return new int[]{PrivilegedProtocol.INSPECT_UNAVAILABLE, 0, 0};
        }
        try {
            UiAutomation automation = ensureConnected();
            if (automation == null) {
                return new int[]{PrivilegedProtocol.INSPECT_UNAVAILABLE, 0, 0};
            }
            SparseArray<List<AccessibilityWindowInfo>> all = automation.getWindowsOnAllDisplays();
            if (all == null) {
                return new int[]{PrivilegedProtocol.INSPECT_OTHER, 0, 0};
            }
            List<AccessibilityWindowInfo> windows = all.get(displayId);
            if (windows == null || windows.isEmpty()) {
                return new int[]{PrivilegedProtocol.INSPECT_OTHER, 0, 0};
            }

            Rect targetHit = new Rect();
            Rect homeHit = new Rect();
            boolean hasTargetPkg = false;

            for (int i = 0; i < windows.size(); i++) {
                AccessibilityWindowInfo w = windows.get(i);
                if (w == null) {
                    continue;
                }
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null) {
                    continue;
                }
                try {
                    CharSequence rootPkg = root.getPackageName();
                    if (rootPkg != null && packageName.contentEquals(rootPkg)) {
                        hasTargetPkg = true;
                        scanNetease(root, width, height, targetHit, homeHit);
                    }
                } finally {
                    root.recycle();
                }
                if (!targetHit.isEmpty()) {
                    return new int[]{PrivilegedProtocol.INSPECT_TARGET, 0, 0};
                }
            }

            if (!homeHit.isEmpty()) {
                return new int[]{
                        PrivilegedProtocol.INSPECT_HOME,
                        homeHit.centerX(),
                        homeHit.centerY()
                };
            }
            if (hasTargetPkg) {
                return new int[]{PrivilegedProtocol.INSPECT_OTHER, 0, 0};
            }
            return new int[]{PrivilegedProtocol.INSPECT_OTHER, 0, 0};
        } catch (Throwable t) {
            close();
            return new int[]{PrivilegedProtocol.INSPECT_UNAVAILABLE, 0, 0};
        }
    }

    private static void scanNetease(AccessibilityNodeInfo node, int width, int height,
            Rect targetHit, Rect homeHit) {
        if (node == null || !targetHit.isEmpty()) {
            return;
        }
        String vid = node.getViewIdResourceName();
        if (vid != null && node.isVisibleToUser()) {
            if (ID_NETEASE_TARGET_VINYL.equals(vid)) {
                Rect r = new Rect();
                node.getBoundsInScreen(r);
                if (isOnScreen(r, width, height)) {
                    targetHit.set(r);
                    return;
                }
            } else if (homeHit.isEmpty() && ID_NETEASE_HOME_VINYL.equals(vid)) {
                Rect r = new Rect();
                node.getBoundsInScreen(r);
                if (isOnScreen(r, width, height)) {
                    homeHit.set(r);
                }
            }
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) {
                continue;
            }
            try {
                scanNetease(child, width, height, targetHit, homeHit);
            } finally {
                child.recycle();
            }
            if (!targetHit.isEmpty()) {
                return;
            }
        }
    }

    private static boolean isOnScreen(Rect r, int width, int height) {
        return r.width() > 0 && r.height() > 0
                && r.right > 0 && r.bottom > 0
                && r.left < width && r.top < height;
    }

    private UiAutomation ensureConnected() throws Exception {
        if (ui != null) {
            return ui;
        }
        HandlerThread ht = new HandlerThread("dashcast-a11y");
        ht.setDaemon(true);
        ht.start();
        Object conn = Class.forName("android.app.UiAutomationConnection")
                .getDeclaredConstructor().newInstance();
        Constructor<UiAutomation> ctor = UiAutomation.class.getDeclaredConstructor(
                Looper.class, Class.forName("android.app.IUiAutomationConnection"));
        ctor.setAccessible(true);
        UiAutomation automation = ctor.newInstance(ht.getLooper(), conn);
        Method connect = UiAutomation.class.getDeclaredMethod("connect", int.class);
        connect.setAccessible(true);
        // FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES = 1，避免顶掉车机语音辅助服务
        connect.invoke(automation, 1);
        AccessibilityServiceInfo info = automation.getServiceInfo();
        if (info != null) {
            info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                    | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
            automation.setServiceInfo(info);
        }
        this.thread = ht;
        this.ui = automation;
        return automation;
    }

    synchronized void close() {
        UiAutomation automation = ui;
        ui = null;
        if (automation != null) {
            try {
                Method disconnect = UiAutomation.class.getDeclaredMethod("disconnect");
                disconnect.setAccessible(true);
                disconnect.invoke(automation);
            } catch (Throwable ignored) {
            }
        }
        HandlerThread ht = thread;
        thread = null;
        if (ht != null) {
            ht.quitSafely();
        }
    }
}
