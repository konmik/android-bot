package com.zoffl.mybot.runtime

import androidx.test.filters.LargeTest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AgentInstaller
import com.zoffl.mybot.gateway.runtime.AgentProcessLauncher
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.stopAgentProcess
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.testDeviceSocketServer
import java.io.File
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.context.GlobalContext

@LargeTest
class AgentTimezoneRuntimeTest {
    @Test
    fun launchedLinuxProcessesUsePhoneTimezoneAndDaylightSavingRules() = runBlocking {
        val dependencies = GlobalContext.get()
        val installer = dependencies.get<AgentInstaller>()
        val launcher = dependencies.get<AgentProcessLauncher>()
        val storage = dependencies.get<AgentStorage>()
        val device = dependencies.get<AndroidDeviceControl>()
        val original = TimeZone.getDefault()
        val root = installer.prepare().assertSuccess()
        val utc = File(root, "usr/share/zoneinfo/Etc/UTC").readBytes()
        testDeviceSocketServer().directory().assertSuccess()
        try {
            for ((zone, expected) in listOf(
                "Asia/Kathmandu" to "Asia/Kathmandu\n+0545\n+0545\n-345",
                "Europe/Amsterdam" to "Europe/Amsterdam\n+0100\n+0200\n-60",
            )) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone))
                val owner = device.register(DisplayPolicy.VirtualOnly)
                val session = UUID.randomUUID().toString()
                var process: Process? = null
                try {
                    val script = "cat /etc/timezone; date -d '2026-01-15T12:00:00Z' +%z; " +
                        "date -d '2026-07-15T12:00:00Z' +%z; " +
                        "node -p \"new Date('2026-01-15T12:00:00Z').getTimezoneOffset()\""
                    val running = launcher.launch(null, session, owner, "/workspace", listOf("/bin/bash", "-c", script)).assertSuccess()
                    process = running
                    val exited = withContext(Dispatchers.IO) { running.waitFor(30, TimeUnit.SECONDS) }
                    if (!exited) stopAgentProcess(running).assertSuccess()
                    val output = running.inputStream.bufferedReader().use { it.readText() }
                    val errors = running.errorStream.bufferedReader().use { it.readText() }
                    assertTrue("Linux timezone command timed out: $errors", exited)
                    assertEquals(errors, 0, running.exitValue())
                    assertEquals(expected, output.trim())
                    assertArrayEquals(utc, File(root, "usr/share/zoneinfo/Etc/UTC").readBytes())
                } finally {
                    process?.let { if (it.isAlive) stopAgentProcess(it).assertSuccess() }
                    device.unregister(owner).join()
                    File(storage.sessions, session).let { if (it.exists()) assertTrue(it.deleteRecursively()) }
                }
            }
        } finally {
            TimeZone.setDefault(original)
            installer.refreshTimezones().assertSuccess()
        }
    }
}
