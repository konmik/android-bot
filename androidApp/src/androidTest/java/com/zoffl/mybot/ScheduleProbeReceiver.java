package com.zoffl.mybot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import java.time.Instant;

public class ScheduleProbeReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        context.getSharedPreferences("schedule-probe", Context.MODE_PRIVATE).edit()
            .putString("received", Instant.now().toString()).commit();
    }
}
