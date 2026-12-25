package com.zoffl.android.bot.di

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class IsolatedComponentFactoryTest {
    @Test
    fun unrelatedReceiversStillHandleTheirBroadcasts() {
        val app = RuntimeEnvironment.getApplication()
        val receiver = IsolatedComponentFactory().instantiateReceiver(
            javaClass.classLoader!!, ProbeReceiver::class.java.name, Intent(),
        )
        assertTrue(receiver is ProbeReceiver)
        receiver.onReceive(app, Intent())
        assertTrue((receiver as ProbeReceiver).received)
    }
}

class ProbeReceiver : BroadcastReceiver() {
    var received = false

    override fun onReceive(context: Context, intent: Intent) {
        received = true
    }
}
