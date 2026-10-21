package com.zoffl.mybot.device;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

public final class AdbFocusActivity extends Activity {
    private static volatile AdbFocusActivity active;
    private static volatile State state;
    private String token;
    private boolean focused;

    private static final class State {
        final String token;
        final boolean focused;
        State(String token, boolean focused) { this.token = token; this.focused = focused; }
    }

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        token = getIntent().getStringExtra("focusToken");
        if (getDisplay().getDisplayId() == 0 || token == null || token.length() > 128) { finish(); return; }
        active = this;
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        setContentView(new android.view.View(this));
        new Handler(Looper.getMainLooper()).postDelayed(this::finish, 1500);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) { focused = true; new Handler(Looper.getMainLooper()).post(this::finish); }
    }

    @Override public void onDestroy() {
        if (active == this) { state = new State(token, focused); active = null; }
        super.onDestroy();
    }

    static Bundle status(String token) {
        State last = state;
        Bundle result = new Bundle();
        result.putBoolean("finished", last != null && java.util.Objects.equals(last.token, token));
        result.putBoolean("focused", last != null && java.util.Objects.equals(last.token, token) && last.focused);
        return result;
    }

    static void cancel(String token) {
        new Handler(Looper.getMainLooper()).post(() -> {
            AdbFocusActivity activity = active;
            if (activity != null && java.util.Objects.equals(activity.token, token)) activity.finish();
        });
    }
}
