package com.zoffl.mybot;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.TextView;

public class UnlockProbeActivity extends Activity {
    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        TextView text = new TextView(this);
        text.setText("Scheduled screen action");
        text.setTextSize(24);
        setContentView(text);
        sendBroadcast(new Intent(getIntent().getStringExtra("replyAction"))
            .setPackage(getIntent().getStringExtra("replyPackage"))
            .putExtra("displayId", getDisplay().getDisplayId()));
    }
}
