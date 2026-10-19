package com.zoffl.mybot.device;

import android.app.ActivityManager;
import android.content.AttributionSource;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.hardware.display.VirtualDisplay;
import android.media.ImageReader;
import android.net.Uri;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public final class HiddenAppServer {
    private static final String ADDRESS = "02:00:00:00:4d:42";
    private static final Map<String, Target> targets = new HashMap<>();
    private static final List<Target> displays = new ArrayList<>();
    private static final PrintStream output = System.out;
    private static Context context;
    private static Object taskManager;
    private static Method getTasks;
    private static Object[] taskArguments;
    private static Handler handler;
    private static Object virtualDevice;

    private static final class Target {
        final VirtualDisplay display;
        final ImageReader reader;
        final int displayId;
        int taskId = -1;
        boolean takenOver;

        Target(VirtualDisplay display, ImageReader reader) {
            this.display = display;
            this.reader = reader;
            displayId = display.getDisplay().getDisplayId();
        }
    }

    public static void main(String[] args) throws Exception {
        Looper.prepareMainLooper();
        handler = new Handler(Looper.getMainLooper());
        Class<?> thread = Class.forName("android.app.ActivityThread");
        Object activityThread = thread.getMethod("systemMain").invoke(null);
        Context system = (Context) thread.getMethod("getSystemContext").invoke(activityThread);
        context = new ContextWrapper(system.createPackageContext("com.android.shell", 0)) {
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
        tasks();
        send(new JSONObject().put("event", "ready"));
        new Thread(HiddenAppServer::serve, "mybot-hidden-protocol").start();
        handler.postDelayed(new Runnable() {
            public void run() {
                synchronized (targets) {
                    try {
                        List<ActivityManager.RunningTaskInfo> tasks = displays.isEmpty() ? new ArrayList<>() : tasks();
                        for (Map.Entry<String, Target> entry : targets.entrySet()) {
                            Target target = entry.getValue();
                            if (!target.takenOver && moved(target, tasks)) {
                                target.takenOver = true;
                                send(new JSONObject().put("event", "takeover").put("owner", entry.getKey()));
                            }
                        }
                        java.util.Iterator<Target> remaining = displays.iterator();
                        while (remaining.hasNext()) {
                            Target target = remaining.next();
                            boolean occupied = false;
                            for (ActivityManager.RunningTaskInfo task : tasks) {
                                if (displayId(task) == target.displayId) occupied = true;
                            }
                            if (target.taskId >= 0 && !occupied) {
                                release(target);
                                remaining.remove();
                            }
                        }
                    } catch (Exception error) {
                        for (Map.Entry<String, Target> entry : targets.entrySet()) {
                            if (!entry.getValue().takenOver) {
                                entry.getValue().takenOver = true;
                                try { send(new JSONObject().put("event", "takeover").put("owner", entry.getKey())); }
                                catch (Exception ignored) { }
                            }
                        }
                    }
                }
                handler.postDelayed(this, 200);
            }
        }, 200);
        Looper.loop();
    }

    private static void serve() {
        try (BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            while (true) {
                String line = readLine(input);
                if (line == null) break;
                JSONObject request = new JSONObject(line);
                String id = request.getString("id");
                try {
                    JSONObject result;
                    synchronized (targets) { result = execute(request); }
                    send(new JSONObject().put("id", id).put("ok", true).put("result", result));
                } catch (Exception error) {
                    Throwable cause = error;
                    while (cause instanceof java.lang.reflect.InvocationTargetException && cause.getCause() != null) cause = cause.getCause();
                    String message = cause.getMessage();
                    String code = "user_takeover".equals(message) ? "user_takeover" : "hidden_launch_failed";
                    send(new JSONObject().put("id", id).put("ok", false).put("error", new JSONObject()
                        .put("code", code).put("message", message == null ? cause.toString() : message)));
                }
            }
        } catch (Exception ignored) {
        } finally {
            synchronized (targets) {
                for (Target target : displays) {
                    release(target);
                }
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

    private static JSONObject execute(JSONObject request) throws Exception {
        String operation = request.getString("operation");
        String owner = request.optString("owner");
        JSONObject args = request.optJSONObject("args");
        if ("ping".equals(operation)) return new JSONObject();
        if (owner.isEmpty() || owner.length() > 128) throw new IllegalArgumentException("Invalid hidden owner.");
        if ("clear".equals(operation)) {
            targets.remove(owner);
            return new JSONObject();
        }
        Target target = targets.get(owner);
        if ("launch".equals(operation)) {
            if (target != null && (target.takenOver || moved(target, tasks()))) target = null;
            return launch(owner, args == null ? new JSONObject() : args, target);
        }
        if (target != null) guard(target);
        if (target == null) return new JSONObject().put("displayId", 0);
        if ("back".equals(operation)) {
            Process process = new ProcessBuilder("/system/bin/input", "-d", Integer.toString(target.displayId), "keyevent", "4").start();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("Hidden Back timed out.");
            }
            if (process.exitValue() != 0) throw new IllegalStateException("Android rejected hidden Back.");
        } else if (!"display".equals(operation)) throw new IllegalArgumentException("Unknown hidden operation.");
        return describe(target);
    }

    private static JSONObject launch(String owner, JSONObject args, Target previous) throws Exception {
        Intent intent = intent(args);
        ComponentName resolved = intent.resolveActivity(context.getPackageManager());
        if (resolved == null) {
            throw new IllegalArgumentException("No app can open the hidden intent.");
        }
        Target target = previous == null ? createDisplay() : previous;
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            command("am", "start", "-W", "--display", Integer.toString(target.displayId), intent.toUri(Intent.URI_INTENT_SCHEME));
            long deadline = android.os.SystemClock.uptimeMillis() + 5000;
            while (android.os.SystemClock.uptimeMillis() < deadline) {
                for (ActivityManager.RunningTaskInfo task : tasks()) {
                    if (displayId(task) == target.displayId && task.topActivity != null &&
                            task.topActivity.getPackageName().equals(resolved.getPackageName())) {
                        target.taskId = task.taskId;
                        targets.put(owner, target);
                        return describe(target).put("hidden", true);
                    }
                }
                Thread.sleep(50);
            }
            throw new IllegalStateException("Android did not start the app on the hidden display.");
        } catch (Exception error) {
            if (previous == null) {
                displays.remove(target);
                release(target);
            }
            throw error;
        }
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
            Object params = builderClass.getMethod("build").invoke(builderClass.getConstructor().newInstance());
            virtualDevice = managerClass.getMethod("createVirtualDevice", int.class, paramsClass).invoke(manager, association, params);
        }
        android.util.DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        int width = Math.max(320, metrics.widthPixels);
        int height = Math.max(480, metrics.heightPixels);
        ImageReader reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        reader.setOnImageAvailableListener(source -> {
            android.media.Image image = source.acquireLatestImage();
            if (image != null) image.close();
        }, handler);
        try {
            int flags = 1 | 8 | 1024 | 16384 | 65536 | 256;
            VirtualDisplay display = (VirtualDisplay) virtualDevice.getClass().getMethod("createVirtualDisplay",
                int.class, int.class, int.class, android.view.Surface.class, int.class,
                java.util.concurrent.Executor.class, VirtualDisplay.Callback.class).invoke(virtualDevice,
                width, height, metrics.densityDpi, reader.getSurface(), flags, null, null);
            try {
                Object windows = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null);
                Class.forName("android.view.IWindowManager").getMethod("setDisplayImePolicy", int.class, int.class)
                    .invoke(windows, display.getDisplay().getDisplayId(), 0);
            } catch (Exception error) {
                display.release();
                throw error;
            }
            Target target = new Target(display, reader);
            displays.add(target);
            return target;
        } catch (Exception error) {
            reader.close();
            throw error;
        }
    }

    private static void release(Target target) {
        target.reader.setOnImageAvailableListener(null, null);
        target.display.release();
        target.reader.close();
    }

    private static int association() throws Exception {
        int user = android.os.Process.myUid() / 100000;
        String listing = command("cmd", "companiondevice", "list", Integer.toString(user));
        int existing = ownAssociation(listing);
        if (existing >= 0) return existing;
        command("cmd", "companiondevice", "associate", Integer.toString(user), "com.android.shell", ADDRESS,
            "android.app.role.COMPANION_DEVICE_APP_STREAMING", "true");
        int created = ownAssociation(command("cmd", "companiondevice", "list", Integer.toString(user)));
        if (created < 0) throw new IllegalStateException("Android could not authorize the hidden virtual device.");
        return created;
    }

    private static int ownAssociation(String listing) {
        for (String line : listing.split("\n")) {
            String[] fields = line.trim().split("\\s*\\|\\s*");
            if (fields.length == 3 && fields[1].equals("com.android.shell") && fields[2].equalsIgnoreCase(ADDRESS)) {
                try { return Integer.parseInt(fields[0]); } catch (NumberFormatException ignored) { }
            }
        }
        return -1;
    }

    private static String command(String... args) throws Exception {
        Process process = new ProcessBuilder(args).redirectErrorStream(true).start();
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("Android virtual device setup timed out.");
        }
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
        if (target.taskId < 0) return false;
        for (ActivityManager.RunningTaskInfo task : tasks) {
            if (task.taskId == target.taskId) return displayId(task) != target.displayId;
        }
        return true;
    }

    private static void guard(Target target) throws Exception {
        if (target.takenOver || moved(target, tasks())) {
            target.takenOver = true;
            throw new IllegalStateException("user_takeover");
        }
    }

    private static JSONObject describe(Target target) throws Exception {
        return new JSONObject().put("displayId", target.displayId).put("taskId", target.taskId);
    }

    private static void send(JSONObject message) {
        synchronized (output) {
            output.println(message);
            output.flush();
        }
    }
}
