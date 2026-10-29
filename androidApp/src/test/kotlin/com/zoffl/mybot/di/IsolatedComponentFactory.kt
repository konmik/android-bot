package com.zoffl.mybot.di

import android.app.AppComponentFactory
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.zoffl.mybot.schedule.ScheduleReceiver
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@Implements(AndroidComponentFactory::class)
class IsolatedComponentFactory {
    @Implementation
    fun instantiateReceiver(cl: ClassLoader, className: String, intent: Intent?): BroadcastReceiver =
        if (className == ScheduleReceiver::class.java.name) {
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {}
            }
        } else {
            AppComponentFactory().instantiateReceiver(cl, className, intent)
        }
}
