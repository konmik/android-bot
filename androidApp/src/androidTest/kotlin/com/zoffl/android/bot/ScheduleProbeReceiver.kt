package com.zoffl.android.bot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.time.Instant

class ScheduleProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        context.getSharedPreferences("schedule-probe", Context.MODE_PRIVATE).edit()
            .putString("received", Instant.now().toString()).commit()
    }
}
