package com.zoffl.android.bot.fixture;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.IBinder;
import android.os.Binder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import static android.os.Process.myUid;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import java.io.FileDescriptor;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import org.json.JSONObject;
import org.json.JSONArray;

public final class NativeAdbPairingServer {
    public static void main(String[] arguments) throws Throwable {
        PrintStream output = System.out;
        if (myUid() != 2000) {
            error(output, "The fixture requires the normal shell user.");
            return;
        }
        if (arguments.length != 1 || !("environment".equals(arguments[0]) || "lease".equals(arguments[0]))) {
            error(output, "Expected environment or lease.");
            return;
        }
        try {
            IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "adb");
            if (binder == null) {
                error(output, "ADB service is unavailable.");
                return;
            }
            Class<?> api = Class.forName("android.debug.IAdbManager");
            Object manager = Class.forName("android.debug.IAdbManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, binder);
            Looper.prepareMainLooper();
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object thread = activityThread.getMethod("systemMain").invoke(null);
            Context system = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
            ApplicationInfo application = system.getPackageManager().getApplicationInfo("com.android.shell", 0);
            Class<?> compatibility = Class.forName("android.content.res.CompatibilityInfo");
            Object loaded = activityThread.getMethod("getPackageInfoNoCheck", ApplicationInfo.class, compatibility)
                    .invoke(thread, application, compatibility.getField("DEFAULT_COMPATIBILITY_INFO").get(null));
            Method factory = Class.forName("android.app.ContextImpl").getDeclaredMethod(
                    "createAppContext", activityThread, Class.forName("android.app.LoadedApk"), String.class);
            factory.setAccessible(true);
            Context context = (Context) factory.invoke(null, thread, loaded, "com.android.shell");
            WifiInfo wifi = context.getSystemService(WifiManager.class).getConnectionInfo();
            JSONObject globals = globals();
            int connectionPort = (Integer) api.getMethod("getAdbWirelessPort").invoke(manager);
            if ("environment".equals(arguments[0])) {
                JSONObject result = new JSONObject().put("event", "environment").put("uid", myUid())
                        .put("opPackage", context.getOpPackageName()).put("globals", globals)
                        .put("networkId", wifi == null ? -1 : wifi.getNetworkId())
                        .put("bssid", wifi == null ? JSONObject.NULL : wifi.getBSSID())
                        .put("connectionPort", connectionPort);
                output.println(result);
                output.flush();
                return;
            }
            if (!"1".equals(globals.optString("adb_enabled", null))) {
                error(output, "ADB transport must already be enabled.");
                return;
            }
            if (wifi == null || wifi.getNetworkId() < 0 || wifi.getBSSID() == null || wifi.getBSSID().isEmpty()) {
                error(output, "A connected Wi-Fi network with a readable BSSID is required.");
                return;
            }
            lease(api, manager, wifi.getBSSID(), wifi.getSSID(), globals, output);
        } catch (Exception failure) {
            Throwable cause = failure instanceof InvocationTargetException
                    ? ((InvocationTargetException) failure).getTargetException() : failure;
            error(output, cause.getClass().getName() + ": " + cause.getMessage());
        }
    }

    private static void lease(Class<?> api, Object manager, String bssid, String ssid,
                              JSONObject original, PrintStream output) throws Throwable {
        boolean pairingAttempted = false;
        boolean environmentChanged = false;
        boolean wifiChangeAttempted = false;
        boolean callbackRegistered = false;
        CountDownLatch wifiEnabled = new CountDownLatch(1);
        CountDownLatch wifiDisabled = new CountDownLatch(1);
        Class<?> callbackApi = Class.forName("android.debug.IAdbCallback");
        Binder callbackBinder = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                if (code != IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags);
                data.enforceInterface("android.debug.IAdbCallback");
                boolean enabled = data.readBoolean();
                byte transport = data.readByte();
                data.enforceNoDataAvail();
                if (transport == 1) {
                    if (enabled) wifiEnabled.countDown();
                    else wifiDisabled.countDown();
                }
                return true;
            }
        };
        Object callback = Class.forName("android.debug.IAdbCallback$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, callbackBinder);
        Throwable primary = null;
        try {
            api.getMethod("registerCallback", callbackApi).invoke(manager, callback);
            callbackRegistered = true;
            environmentChanged = true;
            command("settings", "put", "global", "development_settings_enabled", "1");
            wifiChangeAttempted = !"1".equals(original.optString("adb_wifi_enabled", null));
            api.getMethod("allowWirelessDebugging", boolean.class, String.class, String.class).invoke(manager, false, bssid, ssid);
            int startedPort = awaitWirelessStarted(api, manager);
            if (!"1".equals(original.optString("adb_wifi_enabled", null))) {
                command("settings", "put", "global", "adb_wifi_enabled", "1");
                if (!wifiEnabled.await(5, TimeUnit.SECONDS)) throw new IOException("The ADB service did not enable wireless debugging.");
            }
            pairingAttempted = true;
            api.getMethod("enablePairingByPairingCode").invoke(manager);
            output.println(new JSONObject().put("event", "started").put("connectionPort", startedPort));
            output.flush();
            StructPollfd input = new StructPollfd();
            input.fd = FileDescriptor.in;
            input.events = (short) (OsConstants.POLLIN | OsConstants.POLLHUP);
            if (Os.poll(new StructPollfd[] { input }, 30_000) == 0) {
                error(output, "The pairing lease exceeded thirty seconds.");
            }
        } catch (Throwable failure) {
            primary = failure;
            throw failure;
        } finally {
            List<Throwable> failures = finishLease(api, manager, pairingAttempted, environmentChanged,
                    wifiChangeAttempted, wifiEnabled, wifiDisabled, original, output);
            if (callbackRegistered) {
                try { api.getMethod("unregisterCallback", callbackApi).invoke(manager, callback); }
                catch (Throwable failure) { failures.add(failure); }
            }
            if (!failures.isEmpty()) {
                Throwable cleanup = failures.get(0);
                for (int index = 1; index < failures.size(); index++) cleanup.addSuppressed(failures.get(index));
                if (primary != null) primary.addSuppressed(cleanup);
                else throw cleanup;
            }
        }
    }

    private static List<Throwable> finishLease(Class<?> api, Object manager,
            boolean pairingAttempted, boolean environmentChanged, boolean wifiChangeAttempted,
            CountDownLatch wifiEnabled, CountDownLatch wifiDisabled, JSONObject original, PrintStream output) {
        List<Throwable> failures = new ArrayList<>();
        int activePort = 0;
        try { activePort = (Integer) api.getMethod("getAdbWirelessPort").invoke(manager); }
        catch (Throwable failure) { failures.add(failure); }
        if (pairingAttempted) {
            try { api.getMethod("disablePairing").invoke(manager); }
            catch (Throwable failure) { failures.add(failure); }
        }
        boolean settingsStopped = !environmentChanged;
        if (environmentChanged) {
            if (wifiChangeAttempted && wifiEnabled.getCount() != 0) {
                try {
                    command("settings", "put", "global", "adb_wifi_enabled", "1");
                    if (!wifiEnabled.await(5, TimeUnit.SECONDS)) throw new IOException("The ADB service did not acknowledge wireless debugging ownership.");
                } catch (Throwable failure) { failures.add(failure); }
            }
            try { settingsStopped = stopSettings(); }
            catch (Throwable failure) { failures.add(failure); }
            if (!settingsStopped) failures.add(new IOException("Settings did not stop; developer settings were preserved to protect ADB."));
            for (String key : new String[] {"development_settings_enabled", "adb_wifi_enabled", "adb_enabled"}) {
                if (!settingsStopped && "development_settings_enabled".equals(key)) continue;
                try {
                    if (original.isNull(key)) command("settings", "delete", "global", key);
                    else command("settings", "put", "global", key, original.getString(key));
                } catch (Throwable failure) { failures.add(failure); }
            }
        }
        if (wifiChangeAttempted) {
            try {
                if (!wifiDisabled.await(5, TimeUnit.SECONDS)) throw new IOException("The ADB service did not disable wireless debugging.");
                awaitWirelessStopped(api, manager, activePort);
            } catch (Throwable failure) { failures.add(failure); }
        }
        try {
            JSONObject stopped = new JSONObject().put("event", "stopped").put("originalGlobals", original)
                    .put("globals", globals());
            if (!failures.isEmpty()) {
                JSONArray errors = new JSONArray();
                for (Throwable failure : failures) errors.put(failure.getClass().getName() + ": " + failure.getMessage());
                stopped.put("cleanupErrors", errors);
            }
            output.println(stopped);
            output.flush();
        } catch (Throwable failure) { failures.add(failure); }
        return failures;
    }

    private static void awaitWirelessStopped(Class<?> api, Object manager, int activePort) throws Exception {
        long deadline = android.os.SystemClock.uptimeMillis() + 5_000;
        do {
            if ((Integer) api.getMethod("getAdbWirelessPort").invoke(manager) == 0) {
                if (activePort <= 0) return;
                try (Socket probe = new Socket()) {
                    probe.connect(new InetSocketAddress("127.0.0.1", activePort), 200);
                } catch (ConnectException closed) { return; }
            }
            Thread.sleep(20);
        } while (android.os.SystemClock.uptimeMillis() < deadline);
        throw new IOException("The native wireless debugging listener did not stop.");
    }

    private static int awaitWirelessStarted(Class<?> api, Object manager) throws Exception {
        long deadline = android.os.SystemClock.uptimeMillis() + 5_000;
        do {
            int port = (Integer) api.getMethod("getAdbWirelessPort").invoke(manager);
            if (port > 0) return port;
            Thread.sleep(20);
        } while (android.os.SystemClock.uptimeMillis() < deadline);
        throw new IOException("The native wireless debugging listener did not start.");
    }

    private static JSONObject globals() throws Exception {
        JSONObject values = new JSONObject();
        for (String key : new String[] {"development_settings_enabled", "adb_wifi_enabled", "adb_enabled"}) {
            String value = command("settings", "get", "global", key).trim();
            values.put(key, "null".equals(value) ? JSONObject.NULL : value);
        }
        return values;
    }

    private static String command(String... arguments) throws Exception {
        Process process = new ProcessBuilder(arguments).redirectErrorStream(true).start();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) throw new IOException("The native administrative command timed out.");
            String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            if (process.exitValue() != 0) throw new IOException("The native administrative command failed: " + output.trim());
            return output;
        } finally {
            closeProcess(process);
        }
    }

    private static boolean stopSettings() throws Exception {
        Process stop = new ProcessBuilder("am", "force-stop", "com.android.settings")
                .redirectErrorStream(true).start();
        try {
            if (!stop.waitFor(5, TimeUnit.SECONDS) || stop.exitValue() != 0) return false;
        } finally {
            closeProcess(stop);
        }
        long deadline = android.os.SystemClock.uptimeMillis() + 2_000;
        do {
            Process query = new ProcessBuilder("pidof", "com.android.settings").start();
            try {
                if (!query.waitFor(1, TimeUnit.SECONDS)) return false;
                if (query.exitValue() != 0) return true;
            } finally {
                closeProcess(query);
            }
        } while (android.os.SystemClock.uptimeMillis() < deadline);
        return false;
    }

    private static void closeProcess(Process process) throws IOException {
        try (OutputStream input = process.getOutputStream();
             InputStream output = process.getInputStream();
             InputStream errors = process.getErrorStream()) {
            process.destroy();
        }
    }

    private static void error(PrintStream output, String message) {
        output.println("{\"event\":\"error\",\"uid\":" + myUid() + ",\"error\":" + JSONObject.quote(message) + "}");
        output.flush();
    }
}
