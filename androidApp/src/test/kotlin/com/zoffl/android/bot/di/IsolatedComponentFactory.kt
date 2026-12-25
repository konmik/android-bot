package com.zoffl.android.bot.di

import io.mockk.every
import io.mockk.mockk
import android.app.AppComponentFactory
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.zoffl.android.bot.AndroidComponentFactory
import com.zoffl.android.bot.SystemEventReceiver
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@Implements(AndroidComponentFactory::class)
class IsolatedComponentFactory {
    @Implementation
    fun instantiateReceiver(cl: ClassLoader, className: String, intent: Intent?): BroadcastReceiver =
        if (className == SystemEventReceiver::class.java.name) {
            mockk<BroadcastReceiver> {
                every { onReceive(any<Context>(), any<Intent>()) } returns Unit
            }
        } else {
            AppComponentFactory().instantiateReceiver(cl, className, intent)
        }
}
