package com.zoffl.mybot.device;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

final class ScreenUnlock {
    private final Context context;
    private final AtomicBoolean cancelled;
    private final long deadline = SystemClock.uptimeMillis() + 8000;
    private final Object trust;
    private final Object window;
    private final Object power;
    private UiAutomation automation;
    private final java.util.Map<Integer, KeyEvent> pressed = new java.util.HashMap<>();
    private String stage = "validation";

    String stage() { return stage; }

    ScreenUnlock(Context context, AtomicBoolean cancelled) throws Exception {
        this.context = context;
        this.cancelled = cancelled;
        trust = service("trust", "android.app.trust.ITrustManager");
        window = service("window", "android.view.IWindowManager");
        power = service("power", "android.os.IPowerManager");
    }

    boolean unlock(String kind, char[] secret) throws Exception {
        KeyEvent[] events = null;
        boolean connected = false;
        Object connection = null;
        try {
            check();
            if (unlocked()) return true;
            if (!("Pin".equals(kind) || "Password".equals(kind)) || secret.length < 4 || secret.length > 64) return false;
            if ("Pin".equals(kind)) for (char value : secret) if (value < '0' || value > '9') return false;
            for (char value : secret) if (Character.isISOControl(value)) return false;
            events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(secret);
            if (events == null) return false;
            Object activities = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
            Object currentUser = Class.forName("android.app.IActivityManager").getMethod("getCurrentUser").invoke(activities);
            int user = currentUser.getClass().getField("id").getInt(currentUser);
            if (user != android.os.Process.myUid() / 100000) return false;
            stage = "automation_connection";
            connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance();
            automation = (UiAutomation) UiAutomation.class.getConstructor(Looper.class,
                Class.forName("android.app.IUiAutomationConnection")).newInstance(Looper.getMainLooper(), connection);
            UiAutomation.class.getMethod("connectWithTimeout", int.class, long.class).invoke(automation,
                UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES, 1500L);
            connected = true;
            AccessibilityServiceInfo info = automation.getServiceInfo();
            info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            automation.setServiceInfo(info);
            stage = "wake";
            if (!interactive()) key(KeyEvent.KEYCODE_WAKEUP);
            long awakeSince = 0;
            while (true) {
                check();
                Display display = context.getSystemService(DisplayManager.class).getDisplay(0);
                if (interactive() && display != null && display.getState() == Display.STATE_ON) {
                    if (awakeSince == 0) awakeSince = SystemClock.uptimeMillis();
                    if (SystemClock.uptimeMillis() - awakeSince >= 350) break;
                } else awakeSince = 0;
                Thread.sleep(40);
            }
            if (unlocked()) return true;
            stage = "credential_surface";
            Process dismiss = new ProcessBuilder("wm", "dismiss-keyguard").redirectErrorStream(true).start();
            try { dismiss.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS); }
            finally { dismiss.destroy(); }
            AccessibilityNodeInfo field = field(kind);
            if (field == null) {
                swipe();
                while ((field = field(kind)) == null) {
                    check();
                    if (unlocked()) return true;
                    Thread.sleep(60);
                }
            }
            check();
            stage = "clear_field";
            int deleted = 0;
            while (field.getText() != null && field.getText().length() != 0 && !field.isShowingHintText()) {
                if (deleted++ >= 64) return false;
                key(KeyEvent.KEYCODE_DEL);
                field = field(kind);
                if (field == null) return false;
            }
            field = field(kind);
            if (field == null) return false;
            stage = "credential_input";
            for (KeyEvent event : events) {
                check();
                if (unlocked()) return true;
                if (event.getAction() == KeyEvent.ACTION_DOWN && !field.equals(field(kind))) return false;
                inject(KeyEvent.changeTimeRepeat(event, SystemClock.uptimeMillis(), 0));
            }
            stage = "confirmation";
            while (true) {
                check();
                if (unlocked()) return true;
                AccessibilityNodeInfo ready = field(kind);
                if (ready != null) {
                    CharSequence text = ready.getText();
                    if (!field.equals(ready) || text == null || ready.isShowingHintText() || text.length() != secret.length) return false;
                    if (canConfirm(kind, ready)) {
                        check();
                        if (unlocked()) return true;
                        key(KeyEvent.KEYCODE_ENTER);
                        break;
                    }
                }
                Thread.sleep(35);
            }
            while (!unlocked()) { check(); Thread.sleep(50); }
            return true;
        } finally {
            Arrays.fill(secret, '\0');
            if (events != null) Arrays.fill(events, null);
            for (KeyEvent event : pressed.values()) {
                try { send(KeyEvent.changeAction(event, KeyEvent.ACTION_UP)); } catch (Exception ignored) { }
            }
            pressed.clear();
            if (connected) UiAutomation.class.getMethod("disconnect").invoke(automation);
            else if (connection != null) {
                try { connection.getClass().getMethod("disconnect").invoke(connection); } catch (Exception ignored) { }
            }
        }
    }

    private static Object service(String name, String type) throws Exception {
        android.os.IBinder binder = (android.os.IBinder) Class.forName("android.os.ServiceManager")
            .getMethod("getService", String.class).invoke(null, name);
        return Class.forName(type + "$Stub").getMethod("asInterface", android.os.IBinder.class).invoke(null, binder);
    }

    private boolean interactive() throws Exception {
        return context.getSystemService(DisplayManager.class).getDisplay(0).getState() == android.view.Display.STATE_ON;
    }

    private boolean deviceLocked() throws Exception {
        return (Boolean) Class.forName("android.app.trust.ITrustManager").getMethod("isDeviceLocked", int.class, int.class)
            .invoke(trust, android.os.Process.myUid() / 100000, 0);
    }

    private boolean keyguardLocked() throws Exception {
        return (Boolean) Class.forName("android.view.IWindowManager").getMethod("isKeyguardLocked").invoke(window);
    }

    private boolean unlocked() throws Exception {
        return interactive() && !deviceLocked() && !keyguardLocked();
    }

    private void check() throws InterruptedException {
        if (cancelled.get() || Thread.currentThread().isInterrupted() || SystemClock.uptimeMillis() >= deadline) {
            throw new InterruptedException("screen_unlock_failed");
        }
    }

    private AccessibilityNodeInfo field(String kind) throws Exception {
        check();
        if (!deviceLocked() || !keyguardLocked()) return null;
        for (AccessibilityWindowInfo window : automation.getWindows()) {
            if (window.getDisplayId() != 0 || !window.isFocused()) continue;
            AccessibilityNodeInfo root = window.getRoot();
            if (root == null || !"com.android.systemui".contentEquals(root.getPackageName() == null ? "" : root.getPackageName())) continue;
            String id = "com.android.systemui:id/" + ("Pin".equals(kind) ? "pinEntry" : "passwordEntry");
            for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByViewId(id)) {
                if (!node.isFocused() || !node.isPassword() || !node.isVisibleToUser() || !node.isEnabled()) continue;
                boolean credential = false;
                boolean bouncer = false;
                for (AccessibilityNodeInfo parent = node.getParent(); parent != null; parent = parent.getParent()) {
                    String parentId = parent.getViewIdResourceName();
                    if (("com.android.systemui:id/" + ("Pin".equals(kind) ? "keyguard_pin_view" : "keyguard_password_view")).equals(parentId)) credential = true;
                    if ("com.android.systemui:id/keyguard_bouncer_container".equals(parentId)) bouncer = true;
                }
                if (credential && bouncer) return node;
            }
        }
        return null;
    }

    private void key(int code) throws Exception {
        long now = SystemClock.uptimeMillis();
        inject(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0));
        inject(new KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0));
    }

    private boolean canConfirm(String kind, AccessibilityNodeInfo field) {
        if ("Password".equals(kind)) return true;
        for (AccessibilityNodeInfo parent = field.getParent(); parent != null; parent = parent.getParent()) {
            if (!"com.android.systemui:id/keyguard_pin_view".equals(parent.getViewIdResourceName())) continue;
            for (AccessibilityNodeInfo enter : parent.findAccessibilityNodeInfosByViewId("com.android.systemui:id/key_enter")) {
                if (enter.isVisibleToUser() && enter.isEnabled()) return true;
            }
            return false;
        }
        return false;
    }

    private void swipe() throws Exception {
        android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
        context.getSystemService(DisplayManager.class).getDisplay(0).getRealMetrics(metrics);
        long start = SystemClock.uptimeMillis();
        for (int step = 0; step <= 12; step++) {
            check();
            int action = step == 0 ? MotionEvent.ACTION_DOWN : step == 12 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
            MotionEvent event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                metrics.widthPixels / 2f, metrics.heightPixels * (0.85f - 0.65f * step / 12), 0);
            event.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            try { inject(event); } finally { event.recycle(); }
            Thread.sleep(20);
        }
    }

    private void inject(InputEvent event) throws Exception {
        check();
        send(event);
        if (event instanceof KeyEvent) {
            KeyEvent key = (KeyEvent) event;
            if (key.getAction() == KeyEvent.ACTION_DOWN) pressed.put(key.getKeyCode(), key);
            else pressed.remove(key.getKeyCode());
        }
    }

    private void send(InputEvent event) throws Exception {
        InputEvent.class.getMethod("setDisplayId", int.class).invoke(event, 0);
        Class<?> manager = Class.forName("android.hardware.input.InputManagerGlobal");
        boolean accepted = (Boolean) manager.getMethod("injectInputEvent", InputEvent.class, int.class)
            .invoke(manager.getMethod("getInstance").invoke(null), event, 2);
        if (!accepted) throw new IllegalStateException("screen_unlock_failed");
    }
}
