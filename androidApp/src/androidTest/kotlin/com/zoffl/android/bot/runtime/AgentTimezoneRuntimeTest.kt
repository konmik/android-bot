package com.zoffl.android.bot.runtime

import androidx.test.filters.LargeTest
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.runtime.AgentInstaller
import com.zoffl.android.bot.gateway.runtime.LinuxProcesses
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.testDeviceSocketGateway
import java.io.File
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.koin.core.context.GlobalContext

@LargeTest
class AgentTimezoneRuntimeTest {
    @Test
    fun launchedLinuxProcessesUsePhoneTimezoneAndDaylightSavingRules() = runBlocking {
        val dependencies = GlobalContext.get()
        val installer = dependencies.get<AgentInstaller>()
        val launcher = dependencies.get<LinuxProcesses>()
        val device = dependencies.get<AndroidDeviceControl>()
        val original = TimeZone.getDefault()
        val root = installer.prepare().assertSuccess()
        val utc = File(root, "usr/share/zoneinfo/Etc/UTC").readBytes()
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        try {
            for ((zone, expected) in listOf(
                "Asia/Kathmandu" to "Asia/Kathmandu\n+0545\n+0545\n-345",
                "Europe/Amsterdam" to "Europe/Amsterdam\n+0100\n+0200\n-60",
            )) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone))
                val owner = device.register(DisplayPolicy.VirtualOnly)

                try {
                    val script = "cat /etc/timezone; date -d '2026-01-15T12:00:00Z' +%z; " +
                        "date -d '2026-07-15T12:00:00Z' +%z; " +
                        "node -p \"new Date('2026-01-15T12:00:00Z').getTimezoneOffset()\""
                    val output = runGuestCommand(launcher, "/workspace", owner, script, 30_000)
                    assertEquals(expected, output)
                    assertArrayEquals(utc, File(root, "usr/share/zoneinfo/Etc/UTC").readBytes())
                } finally {
                    device.unregister(owner)
                }
            }
        } finally {
            testDeviceSocketGateway().release(socketRetention)
            TimeZone.setDefault(original)
            installer.refreshTimezones().assertSuccess()
        }
    }
}
