package com.zoffl.mybot;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.view.ViewTreeObserver;
import android.widget.TextView;

public class SlowAccessibilityActivity extends Activity {
    public static final String RECEIVER = "receiver";
    public static final String FINISH = "finish";
    public static final int BLOCKED = 1;
    public static final int UNBLOCKED = 2;
    public static final String LABEL = "External app accessibility fixture";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (getIntent().getBooleanExtra(FINISH, false)) {
            finish();
            return;
        }
        ResultReceiver receiver = getIntent().getParcelableExtra(RECEIVER);
        TextView text = new TextView(this);
        text.setText(LABEL);
        text.setTextSize(24f);
        text.setPadding(32, 100, 32, 32);
        setContentView(text);
        text.getViewTreeObserver().addOnDrawListener(new ViewTreeObserver.OnDrawListener() {
            private boolean drawn;

            @Override
            public void onDraw() {
                if (drawn) return;
                drawn = true;
                text.post(() -> {
                    text.getViewTreeObserver().removeOnDrawListener(this);
                    text.postDelayed(() -> {
                        receiver.send(BLOCKED, Bundle.EMPTY);
                        SystemClock.sleep(3500);
                        receiver.send(UNBLOCKED, Bundle.EMPTY);
                        new Handler(Looper.getMainLooper()).postDelayed(() -> finish(), 5000);
                    }, 1000);
                });
            }
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.getBooleanExtra(FINISH, false)) finish();
    }
}
