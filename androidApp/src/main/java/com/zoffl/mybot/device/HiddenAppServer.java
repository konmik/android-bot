package com.zoffl.mybot.device;

import android.app.ActivityManager;
import android.companion.AssociationInfo;
import android.companion.CompanionDeviceManager;
import android.content.AttributionSource;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.util.DisplayMetrics;
import android.util.Base64;
import android.os.Bundle;
import java.io.ByteArrayOutputStream;
import android.hardware.display.VirtualDisplay;
import android.media.ImageReader;
import android.net.Uri;
import android.net.MacAddress;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public final class HiddenAppServer {
    private static String inputMethod;
    private static Uri inputProvider;
    private static final String ADDRESS = "02:00:00:00:4d:42";
    private static final HiddenDisplayPool<Target> pool = new HiddenDisplayPool<>();
    private static final java.util.concurrent.ScheduledExecutorService commands = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    private static java.util.concurrent.ScheduledFuture<?> idleRelease;
    private enum DisplayPolicy { PhysicalAllowed, VirtualOnly }
    private static final Map<String, DisplayPolicy> owners = new java.util.concurrent.ConcurrentHashMap<>();
    private static final PrintStream output = System.out;
    private static Context context;
    private static Object taskManager;
    private static Method getTasks;
    private static Object[] taskArguments;
    private static Handler handler;
    private static Object virtualDevice;
    private static java.io.RandomAccessFile processLockFile;
    private static java.nio.channels.FileLock processLock;
    private static final Map<String, java.util.concurrent.atomic.AtomicBoolean> unlocks = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class CommandFailure extends Exception {
        final String code;
        CommandFailure(String code, Throwable error) { super(error.toString(), error); this.code = code; }
        CommandFailure(String code, String message) { super(message); this.code = code; }
    }

    private static final class Target {
        final VirtualDisplay display;
        final ImageReader reader;
        final int displayId;
        int taskId = -1;
        final java.util.Set<Integer> taskIds = new java.util.HashSet<>();
        boolean released;
        volatile boolean takenOver;
        volatile Bitmap frame;
        volatile long frameAt;
        volatile long captureAfter;

        Target(VirtualDisplay display, ImageReader reader) {
            this.display = display;
            this.reader = reader;
            displayId = display.getDisplay().getDisplayId();
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) throw new IllegalArgumentException("Missing app package.");
        inputMethod = new ComponentName(args[0], "com.zoffl.mybot.device.AdbInputMethod").flattenToShortString();
        inputProvider = Uri.parse("content://" + args[0] + ".adb-input");
        String lockPath = "/data/local/tmp/mybot-device-control-" + android.os.Process.myUid() / 100000 + ".lock";
        processLockFile = new java.io.RandomAccessFile(lockPath, "rw");
        android.system.Os.chmod(lockPath, 0600);
        processLock = processLockFile.getChannel().lock();
        Looper.prepareMainLooper();
        handler = new Handler(Looper.getMainLooper());
        Class<?> thread = Class.forName("android.app.ActivityThread");
        Object activityThread = thread.getMethod("systemMain").invoke(null);
        Context system = (Context) thread.getMethod("getSystemContext").invoke(activityThread);
        Context shellContext = system.createPackageContext("com.android.shell", 0);
        java.lang.reflect.Field attribution = shellContext.getClass().getDeclaredField("mAttributionSource");
        attribution.setAccessible(true); attribution.set(shellContext, new AttributionSource.Builder(2000).setPackageName("com.android.shell").build());
        context = new ContextWrapper(shellContext) {
            public Context getApplicationContext() { return this; }
            public String getOpPackageName() { return "com.android.shell"; }
            public AttributionSource getAttributionSource() {
                return new AttributionSource.Builder(2000).setPackageName("com.android.shell").build();
            }
        };
        taskManager = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
        for (Method method : Class.forName("android.app.IActivityTaskManager").getMethods()) {
            if (!method.getName().equals("getTasks")) continue;
            Class<?>[] types = method.getParameterTypes();
            if (types.length == 0 || types[0] != int.class) continue;
            Object[] values = new Object[types.length];
            values[0] = 200;
            boolean supported = true;
            for (int i = 1; i < types.length; i++) {
                if (types[i] == boolean.class) values[i] = false;
                else if (types[i] == int.class) values[i] = -1;
                else supported = false;
            }
            if (supported) {
                getTasks = method;
                taskArguments = values;
                break;
            }
        }
        if (getTasks == null) throw new IllegalStateException("Android cannot report app task displays.");
        recoverInput();
        if (args.length > 1 && "--recover".equals(args[1])) { System.exit(0); return; }
        tasks();
        send(new JSONObject().put("event", "ready"));
        new Thread(HiddenAppServer::serve, "mybot-hidden-protocol").start();
        commands.scheduleWithFixedDelay(() -> {
            Target target = pool.target;
            if (target == null) return;
            try {
                List<ActivityManager.RunningTaskInfo> current = tasks();
                if (moved(target, current)) takeover(target);
                else for (ActivityManager.RunningTaskInfo task : current) {
                    if (displayId(task) == target.displayId) target.taskIds.add(task.taskId);
                }
            } catch (Exception error) {
                takeover(target);
            }
        }, 200, 200, TimeUnit.MILLISECONDS);
        Looper.loop();
    }

    private static void serve() {
        try (BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            while (true) {
                String line = readLine(input);
                if (line == null) break;
                JSONObject request = new JSONObject(line);
                line = null;
                String id = request.getString("id");
                String operation = request.optString("operation");
                if ("cancel-unlock".equals(operation)) {
                    java.util.concurrent.atomic.AtomicBoolean cancelled = unlocks.get(request.optString("attempt"));
                    if (cancelled != null) cancelled.set(true);
                    continue;
                }
                boolean unlocking = "unlock-screen".equals(operation);
                java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
                if (unlocking) unlocks.put(id, cancelled);
                commands.submit(() -> {
                ScreenUnlock unlocker = null;
                try {
                    JSONObject result;
                    if (unlocking) {
                        if (owners.get(request.optString("owner")) != DisplayPolicy.PhysicalAllowed) throw new CommandFailure("policy_denied", "Physical unlock is unavailable.");
                        unlocker = new ScreenUnlock(context, cancelled);
                        JSONObject arguments = request.getJSONObject("args");
                        char[] secret = arguments.getString("secret").toCharArray();
                        arguments.remove("secret");
                        if (!unlocker.unlock(arguments.getString("kind"), secret)) {
                            throw new IllegalStateException("screen_unlock_failed");
                        }
                        result = new JSONObject().put("unlocked", true);
                    } else result = executePreservingFocus(request);
                    send(new JSONObject().put("id", id).put("ok", true).put("result", result));
                } catch (Exception | LinkageError error) {
                    if (unlocking) {
                        send(new JSONObject().put("id", id).put("ok", false).put("error", new JSONObject()
                            .put("code", "screen_unlock_failed").put("stage", unlocker == null ? "initialization" : unlocker.stage())
                            .put("message", "Screen unlock was not confirmed. Replace the screen credential in Settings.")));
                        return null;
                    }
                    Throwable cause = error;
                    while (cause instanceof java.lang.reflect.InvocationTargetException && cause.getCause() != null) cause = cause.getCause();
                    String message = cause.getMessage();
                    String code = cause instanceof CommandFailure ? ((CommandFailure) cause).code : message != null && message.matches("[a-z_]+") ? message : ("launch".equals(request.optString("operation")) ? "hidden_launch_failed" : "adb_failed");
                    send(new JSONObject().put("id", id).put("ok", false).put("error", new JSONObject()
                        .put("code", code).put("message", message == null ? cause.toString() : message)));
                } finally { if (unlocking) { unlocks.remove(id); request.remove("args"); } }
                return null;
                });
            }
        } catch (Exception ignored) {
        } finally {
            for (java.util.concurrent.atomic.AtomicBoolean cancelled : unlocks.values()) cancelled.set(true);
            commands.shutdownNow();
            try { commands.awaitTermination(8, TimeUnit.SECONDS); recoverInput(); } catch (Exception ignored) { }
            destroyPool();
            if (virtualDevice != null) {
                try { virtualDevice.getClass().getMethod("close").invoke(virtualDevice); } catch (Exception ignored) { }
                virtualDevice = null;
            }
            System.exit(0);
        }
    }

    private static String readLine(BufferedReader input) throws Exception {
        StringBuilder line = new StringBuilder();
        int value;
        while ((value = input.read()) != -1 && value != '\n') {
            if (line.length() >= 1_048_576) throw new IllegalArgumentException("Hidden request is too large.");
            if (value != '\r') line.append((char) value);
        }
        return value == -1 && line.length() == 0 ? null : line.toString();
    }

    private static JSONObject executePreservingFocus(JSONObject request) throws Exception {
        String operation = request.optString("operation");
        if (!"launch".equals(operation) && !"type".equals(operation) && !"editor-action".equals(operation)) return execute(request);
        Object previous = focusedRoot();
        try { return execute(request); }
        catch (Exception error) {
            Target target = pool.owned(request.optString("owner"));
            if (target != null && "display_unavailable".equals(error.getMessage())) guard(target);
            throw error;
        } finally {
            Target target = pool.owned(request.optString("owner"));
            if (previous != null && target != null) {
                Bundle saved = new Bundle();
                saved.putInt("focusTask", previous.getClass().getField("taskId").getInt(previous));
                saved.putInt("controlledDisplay", target.displayId);
                saved.putInt("controlledTask", target.taskId);
                restoreFocus(saved);
            }
        }
    }

    private static JSONObject execute(JSONObject request) throws Exception {
        String operation = request.getString("operation");
        String owner = request.optString("owner");
        JSONObject args = request.optJSONObject("args");
        if ("ping".equals(operation)) return new JSONObject();
        if (owner.isEmpty() || owner.length() > 128) throw new IllegalArgumentException("Invalid hidden owner.");
        if ("clear".equals(operation)) {
            releaseOwner(owner);
            return new JSONObject();
        }
        if ("bind-owner".equals(operation)) {
            DisplayPolicy policy = DisplayPolicy.valueOf(args.getString("policy"));
            DisplayPolicy existing = owners.putIfAbsent(owner, policy);
            if (existing != null && existing != policy) throw new CommandFailure("policy_denied", "Owner policy cannot change.");
            return new JSONObject();
        }
        DisplayPolicy policy = owners.get(owner);
        if (policy == null) throw new CommandFailure("invalid_owner", "Owner is not registered.");
        boolean strict = policy == DisplayPolicy.VirtualOnly;
        if (strict && ("visible-launch".equals(operation) || "press".equals(operation) && !"back".equals(args.optString("action")))) throw new CommandFailure("policy_denied", "Only virtual app actions are available.");
        Target target = pool.owned(owner);
        if ("launch".equals(operation)) {
            if (pool.target != null && moved(pool.target, tasks())) takeover(pool.target);
            return launch(owner, args == null ? new JSONObject() : args);
        }
        if ("visible-launch".equals(operation)) {
            try {
                Intent launch = intent(args).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                android.app.ActivityOptions options = android.app.ActivityOptions.makeBasic(); options.setLaunchDisplayId(0);
                int result = (Integer) Class.forName("android.app.IActivityTaskManager").getMethod("startActivityAsUser",
                    Class.forName("android.app.IApplicationThread"), String.class, String.class, Intent.class, String.class,
                    IBinder.class, String.class, int.class, int.class, Class.forName("android.app.ProfilerInfo"), Bundle.class, int.class)
                    .invoke(taskManager, null, "com.android.shell", null, launch, launch.getType(), null, null, 0, 0, null, options.toBundle(), android.os.Process.myUid() / 100000);
                if (result < 0) throw new IllegalStateException("Android rejected the intent with result " + result);
            } catch (Exception error) {
                Throwable cause = error;
                while (cause instanceof java.lang.reflect.InvocationTargetException && cause.getCause() != null) cause = cause.getCause();
                throw new CommandFailure("intent_failed", cause);
            }
            releaseOwner(owner);
            return new JSONObject().put("performed", true);
        }
        if (strict && (target == null || target.displayId <= 0)) throw new CommandFailure("hidden_target_required", "Launch an app on a virtual display first.");
        if (target != null) guard(target);
        int displayId = target == null ? 0 : target.displayId;
        if ("display".equals(operation)) return target == null ? geometry(displayId) : describe(target);
        if ("capture".equals(operation)) return capture(target, displayId);
        JSONObject geometry = geometry(displayId);
        if (args != null && args.has("screenWidth") && (args.getInt("screenWidth") != geometry.getInt("screenWidth") || args.getInt("screenHeight") != geometry.getInt("screenHeight") || args.getInt("rotation") != geometry.getInt("rotation"))) throw new IllegalStateException("stale_screenshot");
        if ("tap".equals(operation) || "long-press".equals(operation) || "swipe".equals(operation)) {
            float x = (float) args.getDouble("x"), y = (float) args.getDouble("y");
            float x2 = (float) args.optDouble("x2", x), y2 = (float) args.optDouble("y2", y);
            for (float value : new float[]{x, y, x2, y2}) if (!Float.isFinite(value)) throw new IllegalArgumentException("invalid_arguments");
            if (x < 0 || y < 0 || x2 < 0 || y2 < 0 || x >= geometry.getInt("screenWidth") || x2 >= geometry.getInt("screenWidth") || y >= geometry.getInt("screenHeight") || y2 >= geometry.getInt("screenHeight")) throw new IllegalArgumentException("invalid_arguments");
            if (target != null) guard(target);
            try {
                command("input", "-d", Integer.toString(displayId), "swipe", Float.toString(x), Float.toString(y), Float.toString(x2), Float.toString(y2), Integer.toString(args.getInt("durationMs")));
            } catch (Exception error) { cancelGesture(displayId, x2, y2); throw error; }
        } else if ("press".equals(operation) || "back".equals(operation)) {
            String action = "back".equals(operation) ? "back" : args.getString("action");
            if (displayId != 0 && !"back".equals(action)) throw new IllegalArgumentException("unsupported_action");
            if ("notifications".equals(action) || "quick-settings".equals(action)) command("cmd", "statusbar", "notifications".equals(action) ? "expand-notifications" : "expand-settings");
            else {
                String key = "back".equals(action) ? "4" : "home".equals(action) ? "3" : "recents".equals(action) ? "187" : null;
                if (key == null) throw new IllegalArgumentException("invalid_arguments");
                command("input", "-d", Integer.toString(displayId), "keyevent", key);
            }
        } else if ("type".equals(operation) || "editor-action".equals(operation)) input(target, displayId, operation, args);
        else throw new IllegalArgumentException("Unknown ADB operation.");
        if (target != null && !("back".equals(operation) || ("press".equals(operation) && "back".equals(args.optString("action"))))) guard(target);
        return new JSONObject().put("performed", true);
    }

    private static void cancelGesture(int displayId, float x, float y) {
        long now = android.os.SystemClock.uptimeMillis();
        android.view.MotionEvent event = android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_CANCEL, x, y, 0);
        try {
            event.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            android.view.InputEvent.class.getMethod("setDisplayId", int.class).invoke(event, displayId);
            Class<?> type = Class.forName("android.hardware.input.InputManagerGlobal");
            type.getMethod("injectInputEvent", android.view.InputEvent.class, int.class).invoke(type.getMethod("getInstance").invoke(null), event, 2);
        } catch (Exception ignored) { }
        finally { event.recycle(); }
    }

    private static JSONObject geometry(int displayId) throws Exception {
        Display display = context.getSystemService(DisplayManager.class).getDisplay(displayId);
        if (display == null) throw new IllegalStateException("display_unavailable");
        DisplayMetrics metrics = new DisplayMetrics();
        display.getRealMetrics(metrics);
        return new JSONObject().put("displayId", displayId).put("rotation", display.getRotation()).put("screenWidth", metrics.widthPixels).put("screenHeight", metrics.heightPixels);
    }

    private static JSONObject capture(Target target, int displayId) throws Exception {
        JSONObject result = geometry(displayId);
        Bitmap bitmap;
        if (target == null) {
            Process process = new ProcessBuilder("screencap", "-p").start();
            try {
                bitmap = BitmapFactory.decodeStream(process.getInputStream());
                if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0 || bitmap == null) throw new IllegalStateException("screenshot_failed");
            } finally { process.destroyForcibly(); }
        } else {
            long deadline = android.os.SystemClock.uptimeMillis() + 3000;
            while ((target.frame == null || target.frameAt < target.captureAfter) && android.os.SystemClock.uptimeMillis() < deadline) { guard(target); Thread.sleep(50); }
            synchronized (target) {
                if (target.frame == null || target.frameAt < target.captureAfter) throw new IllegalStateException("screenshot_failed");
                bitmap = target.frame.copy(Bitmap.Config.ARGB_8888, false);
            }
        }
        try {
            if (bitmap.getWidth() != result.getInt("screenWidth") || bitmap.getHeight() != result.getInt("screenHeight")) throw new IllegalStateException("stale_screenshot");
            double scale = Math.min(1.0, 720.0 / Math.min(bitmap.getWidth(), bitmap.getHeight()));
            Bitmap scaled = Bitmap.createScaledBitmap(bitmap, (int)Math.round(bitmap.getWidth() * scale), (int)Math.round(bitmap.getHeight() * scale), true);
            try {
                ByteArrayOutputStream png = new ByteArrayOutputStream(); scaled.compress(Bitmap.CompressFormat.PNG, 100, png);
                result.put("width", scaled.getWidth()).put("height", scaled.getHeight()).put("png", Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP));
            } finally { if (scaled != bitmap) scaled.recycle(); }
            JSONObject after = geometry(displayId);
            if (after.getInt("rotation") != result.getInt("rotation") || after.getInt("screenWidth") != result.getInt("screenWidth") || after.getInt("screenHeight") != result.getInt("screenHeight")) throw new IllegalStateException("stale_screenshot");
            if (target != null) guard(target);
            return result;
        } finally { bitmap.recycle(); }
    }

    private static Bundle providerCall(android.net.Uri uri, String method, String arg, Bundle extras) throws Exception {
        String authority = uri.getAuthority();
        int userId = android.os.Process.myUid() / 100000;
        IBinder token = new android.os.Binder();
        Class<?> managerInterface = Class.forName("android.app.IActivityManager");
        Object manager = ActivityManager.class.getMethod("getService").invoke(null);
        Object holder = managerInterface.getMethod("getContentProviderExternal", String.class, int.class, IBinder.class, String.class)
            .invoke(manager, authority, userId, token, "mybot-input");
        if (holder == null) throw new IllegalStateException("Input provider is unavailable.");
        try {
            Object provider = holder.getClass().getField("provider").get(holder);
            return (Bundle) Class.forName("android.content.IContentProvider").getMethod("call", AttributionSource.class, String.class, String.class, String.class, Bundle.class)
                .invoke(provider, new AttributionSource.Builder(2000).setPackageName("com.android.shell").build(), authority, method, arg, extras);
        } finally {
            managerInterface.getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class)
                .invoke(manager, authority, token, userId);
        }
    }

    private static void input(Target target, int displayId, String operation, JSONObject args) throws Exception {
        boolean deviceInput = target != null && android.os.Build.VERSION.SDK_INT >= 35;
        String component = inputMethod;
        String current = deviceInput ? "" : command("settings", "get", "secure", "default_input_method").trim();
        String previous = current;
        if (component.equals(current) && android.os.Build.VERSION.SDK_INT >= 35) {
            String saved = command("settings", "get", "secure", "default_device_input_method").trim();
            if (!saved.isEmpty() && !"null".equals(saved)) previous = saved;
        }
        String enabled = deviceInput ? "" : command("settings", "get", "secure", "enabled_input_methods").trim();
        Uri uri = inputProvider;
        Bundle recovery = new Bundle(); recovery.putString("previous", previous); recovery.putString("enabled", enabled);
        if (target != null) {
            Object focused = focusedRoot();
            if (focused == null) throw new IllegalStateException("focus_unavailable");
            recovery.putInt("focusTask", focused.getClass().getField("taskId").getInt(focused));
            recovery.putInt("controlledDisplay", displayId);
            recovery.putInt("controlledTask", target.taskId);
        }
        providerCall(uri, "prepare", null, recovery);
        String focusedPackage = null;
        for (ActivityManager.RunningTaskInfo task : tasks()) {
            if (displayId(task) == displayId && task.topActivity != null) { focusedPackage = task.topActivity.getPackageName(); break; }
        }
        if (focusedPackage == null) throw new IllegalStateException("not_found");
        try {
            Bundle request = new Bundle(); request.putInt("displayId", displayId); request.putString("package", focusedPackage); request.putString("operation", "session");
            long previousSession = -1;
            if (!deviceInput) {
                if (!component.equals(current)) {
                    Bundle before = providerCall(uri, "generation", null, new Bundle());
                    previousSession = before == null ? -1 : before.getLong("generation", -1);
                }
                command("ime", "enable", component);
                if (!component.equals(current)) command("ime", "set", component);
            }
            if (target != null) {
                guard(target);
                Class.forName("android.app.IActivityTaskManager").getMethod("setFocusedTask", int.class).invoke(taskManager, target.taskId);
                long focusDeadline = android.os.SystemClock.uptimeMillis() + 2000;
                while (focusedDisplay() != displayId && android.os.SystemClock.uptimeMillis() < focusDeadline) { guard(target); Thread.sleep(50); }
                if (focusedDisplay() != displayId) throw new IllegalStateException("focus_unavailable");
                Bundle before = providerCall(uri, "input", null, request);
                if (before == null || before.containsKey("error") || before.getLong("session", -1) <= previousSession) {
                    renewInputFocus(target, focusedPackage);
                }
            }
            long deadline = android.os.SystemClock.uptimeMillis() + 3000;
            while (android.os.SystemClock.uptimeMillis() < deadline) {
                request.putString("operation", "session"); request.remove("session");
                Bundle session = providerCall(uri, "input", null, request);
                if (session != null && !session.containsKey("error") && session.getLong("session") > previousSession) {
                    request.putLong("session", session.getLong("session")); request.putString("operation", operation);
                    request.putString("inputOwner", args.getString("inputOwner")); request.putString("inputLease", args.getString("inputLease"));
                    if (args.has("value")) request.putString("value", args.getString("value"));
                    Bundle result = providerCall(uri, "input", null, request);
                    if (result != null && !result.containsKey("error")) return;
                    if (result == null || !"stale_input".equals(result.getString("error"))) throw new IllegalStateException(result == null ? "action_failed" : result.getString("error"));
                }
                Thread.sleep(50);
            }
            throw new CommandFailure("not_found", "Tap an editable input field before entering text");
        } finally {
            Thread.interrupted();
            try { if (!deviceInput) restoreInput(uri, previous, enabled); }
            finally { restoreFocus(recovery); }
            providerCall(uri, "clear", null, new Bundle());
        }
    }

    private static void renewInputFocus(Target target, String packageName) throws Exception {
        Class<?> wrapperClass = Class.forName("android.window.WindowInfosListenerForTest");
        Class<?> listenerClass = Class.forName("android.window.WindowInfosListener");
        Class<?> windowClass = Class.forName("android.view.InputWindowHandle");
        int uid = context.getPackageManager().getApplicationInfo(packageName, 0).uid;
        Object wrapper = wrapperClass.getConstructor().newInstance();
        java.util.function.Consumer<Object> consumer = ignored -> {};
        wrapperClass.getMethod("addWindowInfosListener", java.util.function.Consumer.class).invoke(wrapper, consumer);
        try {
            java.lang.reflect.Field listenersField = wrapperClass.getDeclaredField("mListeners");
            listenersField.setAccessible(true);
            Object listener = ((Map<?, ?>) listenersField.get(wrapper)).values().iterator().next();
            long deadline = android.os.SystemClock.uptimeMillis() + 2000;
            Object selected = null;
            while (selected == null && android.os.SystemClock.uptimeMillis() < deadline) {
                guard(target);
                android.util.Pair<?, ?> state = (android.util.Pair<?, ?>) listenerClass.getMethod("register").invoke(listener);
                selected = inputWindow((Object[]) state.first, target.displayId, packageName, uid);
                if (selected == null) Thread.sleep(50);
            }
            if (selected == null) throw new IllegalStateException("focus_unavailable");
            IBinder token = (IBinder) windowClass.getField("token").get(selected);
            String name = (String) windowClass.getField("name").get(selected);
            Class<?> transactionClass = Class.forName("android.view.SurfaceControl$Transaction");
            guard(target);
            try (AutoCloseable transaction = (AutoCloseable) transactionClass.getConstructor().newInstance()) {
                transactionClass.getMethod("removeCurrentInputFocus", int.class).invoke(transaction, target.displayId);
                transactionClass.getMethod("apply", boolean.class).invoke(transaction, true);
            }
            guard(target);
            android.util.Pair<?, ?> state = (android.util.Pair<?, ?>) listenerClass.getMethod("register").invoke(listener);
            Object current = inputWindow((Object[]) state.first, target.displayId, packageName, uid);
            if (current == null || !token.equals(windowClass.getField("token").get(current))) throw new IllegalStateException("focus_unavailable");
            try (AutoCloseable transaction = (AutoCloseable) transactionClass.getConstructor().newInstance()) {
                transactionClass.getMethod("setFocusedWindow", IBinder.class, String.class, int.class).invoke(transaction, token, name, target.displayId);
                transactionClass.getMethod("apply", boolean.class).invoke(transaction, true);
            }
        } finally {
            wrapperClass.getMethod("removeWindowInfosListener", java.util.function.Consumer.class).invoke(wrapper, consumer);
        }
    }

    private static Object inputWindow(Object[] windows, int displayId, String packageName, int uid) throws Exception {
        Class<?> windowClass = Class.forName("android.view.InputWindowHandle");
        Class<?> configClass = Class.forName("android.os.InputConfig");
        int excluded = configClass.getField("NOT_VISIBLE").getInt(null) | configClass.getField("NOT_FOCUSABLE").getInt(null);
        for (Object window : windows) {
            int type = windowClass.getField("layoutParamsType").getInt(window);
            if (windowClass.getField("displayId").getInt(window) == displayId &&
                (windowClass.getField("inputConfig").getInt(window) & excluded) == 0 &&
                (type >= android.view.WindowManager.LayoutParams.FIRST_APPLICATION_WINDOW && type <= android.view.WindowManager.LayoutParams.LAST_APPLICATION_WINDOW ||
                    type >= android.view.WindowManager.LayoutParams.FIRST_SUB_WINDOW && type <= android.view.WindowManager.LayoutParams.LAST_SUB_WINDOW) &&
                windowClass.getField("token").get(window) != null) {
                if (windowClass.getField("ownerUid").getInt(window) != uid || !packageName.equals(windowClass.getField("packageName").get(window))) return null;
                return window;
            }
        }
        return null;
    }

    private static Object focusedRoot() throws Exception {
        return Class.forName("android.app.IActivityTaskManager").getMethod("getFocusedRootTaskInfo").invoke(taskManager);
    }

    private static int focusedDisplay() throws Exception {
        Object focused = focusedRoot();
        return focused == null ? -1 : focused.getClass().getField("displayId").getInt(focused);
    }

    private static void restoreFocus(Bundle saved) throws Exception {
        int previous = saved.getInt("focusTask", -1);
        int controlledDisplay = saved.getInt("controlledDisplay", -1);
        if (previous < 0 || focusedDisplay() != controlledDisplay) return;
        for (ActivityManager.RunningTaskInfo task : tasks()) {
            if (displayId(task) == controlledDisplay) {
                if (task.taskId == saved.getInt("controlledTask", -1)) Class.forName("android.app.IActivityTaskManager").getMethod("setFocusedRootTask", int.class).invoke(taskManager, previous);
                return;
            }
        }
    }

    private static void recoverInput() throws Exception {
        Uri uri = inputProvider;
        Bundle saved = providerCall(uri, "recovery", null, new Bundle());
        if (saved == null) return;
        if (!saved.getString("previous", "").isEmpty()) {
            if (inputMethod.equals(command("settings", "get", "secure", "default_input_method").trim())) {
                restoreInput(uri, saved.getString("previous"), saved.getString("enabled", ""));
            } else {
                if (!java.util.Arrays.asList(saved.getString("enabled", "").split(":")).contains(inputMethod)) command("ime", "disable", inputMethod);
            }
        }
        restoreFocus(saved);
        providerCall(uri, "clear", null, new Bundle());
    }

    private static void restoreInput(android.net.Uri uri, String previous, String enabled) throws Exception {
        if (!previous.isEmpty() && !"null".equals(previous) && inputMethod.equals(command("settings", "get", "secure", "default_input_method").trim())) command("ime", "set", previous);
        if (!java.util.Arrays.asList(enabled.split(":")).contains(inputMethod)) command("ime", "disable", inputMethod);
    }

    private static JSONObject launch(String owner, JSONObject args) throws Exception {
        try {
            Intent intent = intent(args);
            ComponentName resolved = intent.resolveActivity(context.getPackageManager());
            if (resolved == null) throw new IllegalArgumentException("No app can open the hidden intent.");
            boolean continuing = pool.owned(owner) != null;
            Target target = pool.acquire(owner, HiddenAppServer::createDisplay);
            cancelIdleRelease();
            clearFrame(target);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | (continuing ? 0 : Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            command("am", "start", "-W", "--display", Integer.toString(target.displayId), intent.toUri(Intent.URI_INTENT_SCHEME));
            long deadline = android.os.SystemClock.uptimeMillis() + 5000;
            while (android.os.SystemClock.uptimeMillis() < deadline) {
                for (ActivityManager.RunningTaskInfo task : tasks()) {
                    if (displayId(task) != target.displayId) continue;
                    target.taskIds.add(task.taskId);
                    if (task.topActivity != null && task.topActivity.getPackageName().equals(resolved.getPackageName())) {
                        target.taskId = task.taskId;
                        return describe(target).put("hidden", true);
                    }
                }
                Thread.sleep(50);
            }
            throw new IllegalStateException("Android did not start the app on the hidden display.");
        } catch (Exception error) {
            releaseOwner(owner);
            throw error;
        }
    }

    private static void clearFrame(Target target) {
        synchronized (target) {
            target.captureAfter = System.nanoTime();
            if (target.frame != null) { target.frame.recycle(); target.frame = null; }
        }
    }

    private static void cancelIdleRelease() {
        if (idleRelease != null) idleRelease.cancel(false);
        idleRelease = null;
    }

    private static void releaseOwner(String owner) {
        if (!pool.release(owner, android.os.SystemClock.elapsedRealtime())) return;
        clearFrame(pool.target);
        cancelIdleRelease();
        scheduleIdleRelease(pool.generation);
    }

    private static void scheduleIdleRelease(long generation) {
        long delay = Math.max(0, pool.idleDeadline - android.os.SystemClock.elapsedRealtime());
        idleRelease = commands.schedule(() -> {
            Target expired = pool.expire(generation, android.os.SystemClock.elapsedRealtime());
            if (expired != null) { idleRelease = null; release(expired); }
            else if (pool.generation == generation && pool.owner == null && pool.target != null) scheduleIdleRelease(generation);
        }, delay, TimeUnit.MILLISECONDS);
    }

    private static void destroyPool() {
        cancelIdleRelease();
        Target target = pool.destroy();
        if (target != null) release(target);
    }

    private static void takeover(Target target) {
        target.takenOver = true;
        String owner = pool.owner;
        if (owner != null) {
            try { send(new JSONObject().put("event", "takeover").put("owner", owner)); }
            catch (Exception ignored) { }
        }
        destroyPool();
    }

    private static Intent intent(JSONObject args) throws Exception {
        if (args.has("uri")) return Intent.parseUri(args.getString("uri"), Intent.URI_INTENT_SCHEME);
        String packageName = args.optString("package", null);
        if (packageName != null && !args.has("action") && !args.has("data") && !args.has("component")) {
            Intent launcher = context.getPackageManager().getLaunchIntentForPackage(packageName);
            if (launcher == null) throw new IllegalArgumentException("The app has no launcher activity.");
            addExtras(launcher, args.optJSONObject("extras"));
            return launcher;
        }
        Intent intent = new Intent(args.optString("action", Intent.ACTION_VIEW));
        Uri data = args.has("data") ? Uri.parse(args.getString("data")) : null;
        if (args.has("type")) intent.setDataAndType(data, args.getString("type"));
        else intent.setData(data);
        if (packageName != null) intent.setPackage(packageName);
        if (args.has("component")) {
            ComponentName component = ComponentName.unflattenFromString(args.getString("component"));
            if (component == null) throw new IllegalArgumentException("Invalid intent component.");
            intent.setComponent(component);
        }
        JSONArray categories = args.optJSONArray("categories");
        if (args.has("categories") && categories == null) throw new IllegalArgumentException("categories must be an array.");
        if (categories != null) for (int i = 0; i < categories.length(); i++) intent.addCategory(categories.getString(i));
        if (args.has("extras") && args.optJSONObject("extras") == null) throw new IllegalArgumentException("extras must be an object.");
        addExtras(intent, args.optJSONObject("extras"));
        return intent;
    }

    private static void addExtras(Intent intent, JSONObject extras) throws Exception {
        if (extras == null) return;
        java.util.Iterator<String> keys = extras.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object value = extras.get(key);
            if (value == JSONObject.NULL) intent.putExtra(key, (String) null);
            else if (value instanceof String) intent.putExtra(key, (String) value);
            else if (value instanceof Boolean) intent.putExtra(key, (Boolean) value);
            else if (value instanceof Integer) intent.putExtra(key, (Integer) value);
            else if (value instanceof Long) intent.putExtra(key, (Long) value);
            else if (value instanceof Number) intent.putExtra(key, ((Number) value).doubleValue());
            else throw new IllegalArgumentException("Intent extras must be primitive values.");
        }
    }

    private static Target createDisplay() throws Exception {
        if (virtualDevice == null) {
            int association = association();
            Class<?> managerClass = Class.forName("android.companion.virtual.VirtualDeviceManager");
            Class<?> serviceClass = Class.forName("android.companion.virtual.IVirtualDeviceManager");
            IBinder binder = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "virtualdevice");
            if (binder == null) throw new IllegalStateException("Hidden apps require Android virtual device support.");
            Object service = Class.forName("android.companion.virtual.IVirtualDeviceManager$Stub").getMethod("asInterface", IBinder.class).invoke(null, binder);
            Object manager = managerClass.getConstructor(serviceClass, Context.class).newInstance(service, context);
            Class<?> paramsClass = Class.forName("android.companion.virtual.VirtualDeviceParams");
            Class<?> builderClass = Class.forName("android.companion.virtual.VirtualDeviceParams$Builder");
            Object builder = builderClass.getConstructor().newInstance();
            builderClass.getMethod("setLockState", int.class).invoke(builder, 1);
            if (android.os.Build.VERSION.SDK_INT >= 35) builderClass.getMethod("setInputMethodComponent", ComponentName.class)
                .invoke(builder, ComponentName.unflattenFromString(inputMethod));
            Object params = builderClass.getMethod("build").invoke(builder);
            virtualDevice = managerClass.getMethod("createVirtualDevice", int.class, paramsClass).invoke(manager, association, params);
        }
        android.util.DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        int width = Math.max(320, metrics.widthPixels);
        int height = Math.max(480, metrics.heightPixels);
        ImageReader reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        VirtualDisplay display = null;
        try {
            int flags = 1 | 8 | 1024 | 16384 | 256;
            display = (VirtualDisplay) virtualDevice.getClass().getMethod("createVirtualDisplay",
                int.class, int.class, int.class, android.view.Surface.class, int.class,
                java.util.concurrent.Executor.class, VirtualDisplay.Callback.class).invoke(virtualDevice,
                width, height, metrics.densityDpi, reader.getSurface(), flags, null, null);
            IBinder windowBinder = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "window");
            Object windows = Class.forName("android.view.IWindowManager$Stub").getMethod("asInterface", IBinder.class).invoke(null, windowBinder);
            Class.forName("android.view.IWindowManager").getMethod("setDisplayImePolicy", int.class, int.class)
                .invoke(windows, display.getDisplay().getDisplayId(), 0);
            Target target = new Target(display, reader);
            reader.setOnImageAvailableListener(source -> {
                synchronized (target) {
                    if (target.released) return;
                    android.media.Image image = source.acquireLatestImage();
                    if (image == null) return;
                    try {
                        if (image.getTimestamp() < target.captureAfter) return;
                        android.media.Image.Plane plane = image.getPlanes()[0];
                        java.nio.ByteBuffer buffer = plane.getBuffer();
                        int widthPixels = image.getWidth(), heightPixels = image.getHeight();
                        int[] pixels = new int[widthPixels * heightPixels];
                        for (int y = 0; y < heightPixels; y++) for (int x = 0; x < widthPixels; x++) {
                            int at = y * plane.getRowStride() + x * plane.getPixelStride();
                            pixels[y * widthPixels + x] = (buffer.get(at + 3) & 255) << 24 | (buffer.get(at) & 255) << 16 | (buffer.get(at + 1) & 255) << 8 | buffer.get(at + 2) & 255;
                        }
                        Bitmap frame = Bitmap.createBitmap(pixels, widthPixels, heightPixels, Bitmap.Config.ARGB_8888);
                        Bitmap old = target.frame; target.frame = frame; target.frameAt = image.getTimestamp();
                        if (old != null) old.recycle();
                    } finally { image.close(); }
                }
            }, handler);
            return target;
        } catch (Exception error) {
            try { if (display != null) display.release(); }
            finally { reader.close(); }
            throw error;
        }
    }

    private static void release(Target target) {
        synchronized (target) {
            target.released = true;
            if (target.frame != null) { target.frame.recycle(); target.frame = null; }
        }
        try { target.reader.setOnImageAvailableListener(null, null); }
        finally {
            try { target.display.release(); }
            finally { target.reader.close(); }
        }
    }

    private static int association() throws Exception {
        int user = android.os.Process.myUid() / 100000;
        CompanionDeviceManager manager = context.getSystemService(CompanionDeviceManager.class);
        int existing = ownAssociation(manager);
        if (existing >= 0) return existing;
        command("cmd", "companiondevice", "associate", Integer.toString(user), "com.android.shell", ADDRESS,
            "android.app.role.COMPANION_DEVICE_APP_STREAMING", "true");
        int created = ownAssociation(manager);
        if (created < 0) throw new IllegalStateException("Android could not authorize the hidden virtual device.");
        return created;
    }

    private static int ownAssociation(CompanionDeviceManager manager) {
        MacAddress address = MacAddress.fromString(ADDRESS);
        for (AssociationInfo association : manager.getMyAssociations()) {
            if (address.equals(association.getDeviceMacAddress())) return association.getId();
        }
        return -1;
    }

    private static String command(String... args) throws Exception {
        Process process = new ProcessBuilder(args).redirectErrorStream(true).start();
        try {
            if (!process.waitFor(args.length > 0 && "input".equals(args[0]) ? 7 : 5, TimeUnit.SECONDS)) throw new IllegalStateException("ADB command timed out.");
        } catch (Exception error) { process.destroyForcibly(); throw error; }
        StringBuilder result = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null && result.length() < 65536) result.append(line).append('\n');
        }
        if (process.exitValue() != 0) throw new IllegalStateException(result.toString());
        return result.toString();
    }

    private static List<ActivityManager.RunningTaskInfo> tasks() throws Exception {
        List<ActivityManager.RunningTaskInfo> result = new ArrayList<>();
        for (Object task : (List<?>) getTasks.invoke(taskManager, taskArguments)) {
            result.add((ActivityManager.RunningTaskInfo) task);
        }
        return result;
    }

    private static int displayId(ActivityManager.RunningTaskInfo task) throws Exception {
        return task.getClass().getField("displayId").getInt(task);
    }

    private static boolean moved(Target target, List<ActivityManager.RunningTaskInfo> tasks) throws Exception {
        for (ActivityManager.RunningTaskInfo task : tasks) {
            if (target.taskIds.contains(task.taskId) && displayId(task) != target.displayId) return true;
        }
        return false;
    }

    private static void guard(Target target) throws Exception {
        List<ActivityManager.RunningTaskInfo> current = tasks();
        if (target.takenOver || moved(target, current)) {
            takeover(target);
            throw new IllegalStateException("user_takeover");
        }
        for (ActivityManager.RunningTaskInfo task : current) if (displayId(task) == target.displayId) return;
        throw new IllegalStateException("hidden_target_required");
    }

    private static JSONObject describe(Target target) throws Exception {
        return geometry(target.displayId).put("taskId", target.taskId);
    }

    private static void send(JSONObject message) {
        synchronized (output) {
            output.println(message);
            output.flush();
        }
    }
}
