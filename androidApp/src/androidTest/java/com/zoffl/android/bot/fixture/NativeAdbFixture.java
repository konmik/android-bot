package com.zoffl.android.bot.fixture;

import android.os.IBinder;
import android.os.Process;
import java.lang.reflect.Array;
import java.lang.reflect.InvocationTargetException;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONObject;

public final class NativeAdbFixture {
    public static void main(String[] arguments) throws Exception {
        JSONObject output = new JSONObject().put("uid", Process.myUid());
        try {
            boolean list = arguments.length == 1 && "list".equals(arguments[0]);
            boolean unpair = arguments.length == 2 && "unpair".equals(arguments[0])
                    && arguments[1].matches("[0-9A-F]{2}(:[0-9A-F]{2}){15}");
            if (!list && !unpair) {
                throw new IllegalArgumentException("Expected list or unpair with an exact fingerprint.");
            }
            if (Process.myUid() != 2000) {
                throw new IllegalStateException("The fixture must run as the normal shell user.");
            }
            IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "adb");
            if (binder == null) throw new IllegalStateException("ADB service is unavailable.");
            Class<?> api = Class.forName("android.debug.IAdbManager");
            Object manager = Class.forName("android.debug.IAdbManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, binder);
            TreeSet<String> before = fingerprints(api, manager);
            if (unpair && before.contains(arguments[1])) {
                api.getMethod("unpairDevice", String.class).invoke(manager, arguments[1]);
                long deadline = android.os.SystemClock.uptimeMillis() + 3_000;
                do {
                    if (!fingerprints(api, manager).contains(arguments[1])) break;
                    Thread.sleep(20);
                } while (android.os.SystemClock.uptimeMillis() < deadline);
            }
            TreeSet<String> fingerprints = fingerprints(api, manager);
            if (unpair) {
                TreeSet<String> expected = new TreeSet<>(before);
                expected.remove(arguments[1]);
                if (!expected.equals(fingerprints)) throw new IllegalStateException("Exact identity cleanup did not preserve the remaining keys.");
            }
            output.put("fingerprints", new JSONArray(fingerprints));
            output.put("count", fingerprints.size());
        } catch (Exception failure) {
            Throwable cause = failure instanceof InvocationTargetException
                    ? ((InvocationTargetException) failure).getTargetException() : failure;
            output.put("error", cause.getClass().getName() + ": " + cause.getMessage());
        }
        System.out.println(output);
    }

    private static TreeSet<String> fingerprints(Class<?> api, Object manager) throws Exception {
        Object devices = api.getMethod("getPairedDevices").invoke(manager);
        TreeSet<String> fingerprints = new TreeSet<>();
        for (int index = 0; index < Array.getLength(devices); index++) {
            Object entry = Array.get(devices, index);
            Object device = entry.getClass().getField("device").get(entry);
            fingerprints.add((String) device.getClass().getField("guid").get(device));
        }
        return fingerprints;
    }
}
