package com.zoffl.mybot.device;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

public final class AdbInputProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        if ("recover".equals(method) && Binder.getCallingUid() == android.os.Process.myUid()) {
            new Handler(Looper.getMainLooper()).post(() -> AdbInputLeases.recoverIfIdle(() -> {
                String current = android.provider.Settings.Secure.getString(getContext().getContentResolver(), "default_input_method");
                String previous = getContext().getSharedPreferences("adb-input-recovery", 0).getString("previous", "");
                AdbInputMethod input = AdbInputMethod.active;
                if (input != null && input.getDisplay() != null && input.getDisplay().getDisplayId() == 0 &&
                    new android.content.ComponentName(getContext(), AdbInputMethod.class).flattenToShortString().equals(current) && !previous.isEmpty() && !"null".equals(previous)) {
                    try { input.switchInputMethod(previous); }
                    catch (RuntimeException ignored) { }
                }
            }));
            return new Bundle();
        }
        if (Binder.getCallingUid() != 2000) throw new SecurityException("Only Android shell can control the input method.");
        if ("generation".equals(method)) { Bundle result = new Bundle(); result.putLong("generation", AdbInputMethod.generation.get()); return result; }
        android.content.SharedPreferences recovery = getContext().getSharedPreferences("adb-input-recovery", 0);
        if ("prepare".equals(method)) {
            if (extras == null) throw new IllegalArgumentException("Missing input recovery.");
            if (!recovery.edit().putString("previous", extras.getString("previous")).putString("enabled", extras.getString("enabled"))
                .putInt("focusTask", extras.getInt("focusTask", -1)).putInt("controlledDisplay", extras.getInt("controlledDisplay", -1)).putInt("controlledTask", extras.getInt("controlledTask", -1)).commit()) {
                throw new IllegalStateException("Could not save input recovery.");
            }
            return new Bundle();
        }
        if ("clear".equals(method)) {
            if (!recovery.edit().clear().commit()) throw new IllegalStateException("Could not clear input recovery.");
            return new Bundle();
        }
        if ("recovery".equals(method)) {
            Bundle result = new Bundle(); result.putString("previous", recovery.getString("previous", "")); result.putString("enabled", recovery.getString("enabled", ""));
            result.putInt("focusTask", recovery.getInt("focusTask", -1)); result.putInt("controlledDisplay", recovery.getInt("controlledDisplay", -1)); result.putInt("controlledTask", recovery.getInt("controlledTask", -1)); return result;
        }
        if (!"input".equals(method) || extras == null) throw new IllegalArgumentException("Invalid input request.");
        FutureTask<Bundle> task = new FutureTask<>(() -> {
            AdbInputMethod input = AdbInputMethod.active;
            if (input != null) {
                if ("session".equals(extras.getString("operation"))) {
                    Bundle result = input.apply(extras); result.putLong("generation", AdbInputMethod.generation.get()); return result;
                }
                return AdbInputLeases.apply(extras.getString("inputOwner", ""), extras.getString("inputLease", ""), () -> input.apply(extras));
            }
            Bundle result = new Bundle(); result.putString("error", "not_found"); result.putLong("generation", AdbInputMethod.generation.get()); return result;
        });
        new Handler(Looper.getMainLooper()).post(task);
        try { return task.get(3, TimeUnit.SECONDS); }
        catch (java.util.concurrent.ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new IllegalStateException("Input action failed: " + cause, cause);
        } catch (java.util.concurrent.TimeoutException error) {
            task.cancel(false); throw new IllegalStateException("Input action timed out.", error);
        } catch (InterruptedException error) {
            task.cancel(false); Thread.currentThread().interrupt(); throw new IllegalStateException("Input action was interrupted.", error);
        }
    }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) { throw new UnsupportedOperationException(); }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
