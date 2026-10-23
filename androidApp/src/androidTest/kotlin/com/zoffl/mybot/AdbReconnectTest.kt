package com.zoffl.mybot

import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.device.HiddenApps
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbReconnectTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext
    private val helper = "com.zoffl.mybot.device.HiddenAppServer"

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    private fun helperPids(): List<Int> = shell("ps -A -o PID,ARGS").lineSequence().mapNotNull { line ->
        val fields = line.trim().split(Regex("\\s+"), limit = 2)
        fields.firstOrNull()?.toIntOrNull()?.takeIf {
            fields.size == 2 && fields[1].split(Regex("\\s+")).contains(helper)
        }
    }.toList()

    @Test
    fun helperExitReconnectsWithoutChangingTheWirelessPort() = runBlocking {
        val port = checkNotNull(InstrumentationRegistry.getArguments().getString("adbPort")).toInt()
        HiddenApps.start(app)
        HiddenApps.disconnect()
        try {
            HiddenApps.connect(port)
            assertTrue(HiddenApps.connected.value)
            val original = helperPids().single()
            val command = shell("cat /proc/$original/cmdline").split('\u0000')
            assertTrue(command.toString(), command.contains(helper))
            shell("kill $original")
            withTimeout(30_000) {
                while (!HiddenApps.connected.value || helperPids().none { it != original }) delay(100)
            }
            assertEquals(1, helperPids().size)
            assertTrue(HiddenApps.enabled.value)
        } finally {
            HiddenApps.disconnect()
        }
    }
}
