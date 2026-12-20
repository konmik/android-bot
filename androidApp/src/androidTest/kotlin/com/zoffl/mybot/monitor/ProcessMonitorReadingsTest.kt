package com.zoffl.mybot.monitor

import com.zoffl.mybot.fixtures.mockDispatchers
import kotlinx.coroutines.Dispatchers

import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.UUID
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import com.zoffl.mybot.gateway.monitor.MonitorSnapshot
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import io.mockk.mockk
import com.zoffl.mybot.gateway.monitor.RamReading

class ProcessMonitorReadingsTest {
    private suspend fun DeviceSystemMonitor.readRam(proc: File, appPid: Int = Process.myPid(), appUid: Int = Process.myUid()): MonitorSnapshot =
        suspendCoroutineUninterceptedOrReturn { continuation ->
            val method = DeviceSystemMonitor::class.java.getDeclaredMethod(
                "readRam", File::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Continuation::class.java,
            ).apply { isAccessible = true }
            try { method.invoke(this, proc, appPid, appUid, continuation) }
            catch (error: InvocationTargetException) { throw error.targetException }
        }

    @Test
    fun absentProcessDirectoryReportsUnavailableMemory() = runBlocking {
        val missing = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "missing-proc-${UUID.randomUUID()}")
        val reading = DeviceSystemMonitor(mockk(), mockk(), mockDispatchers(Dispatchers.IO)).readRam(missing, appPid = 1)

        assertEquals(RamReading.Unavailable, reading.app)
        assertEquals(RamReading.Unavailable, reading.pi)
        assertEquals(RamReading.Unavailable, reading.other)
    }

    @Test
    fun memoryUnitsAndWhitespaceAreValidatedWithoutLosingZeroReadings() = runBlocking {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "proc-coverage-${UUID.randomUUID()}")
        val app = File(root, "1").apply { mkdirs() }
        try {
            val monitor = DeviceSystemMonitor(mockk(), mockk(), mockDispatchers(Dispatchers.IO))
            for (status in listOf("Name: app\nVmRSS:\t0\t kB \t\r\n", "VmRSS: 0 kB")) {
                File(app, "status").writeText(status)
                assertEquals(MonitorSnapshot(RamReading.Resident(0), RamReading.Stopped, RamReading.Stopped), monitor.readRam(root, appPid = 1))
            }
            for (status in listOf("No memory field", "VmRSS: 1 MB", "VmRSS: 1 kX", "VmRSS: 1kB", "VmRSS: 1 kB!")) {
                File(app, "status").writeText(status)
                assertEquals(RamReading.Unavailable, monitor.readRam(root, appPid = 1).app)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun nonProcessEntriesAreIgnoredAndAnUnidentifiedProcessMakesTotalsUnavailable() = runBlocking {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "proc-coverage-${UUID.randomUUID()}")
        val app = File(root, "1").apply { mkdirs() }
        try {
            File(app, "status").writeText("VmRSS: 1 kB\n")
            File(root, "self").mkdirs()
            File(root, "not-a-pid").writeText("ignore")
            val monitor = DeviceSystemMonitor(mockk(), mockk(), mockDispatchers(Dispatchers.IO))
            assertEquals(MonitorSnapshot(RamReading.Resident(1), RamReading.Stopped, RamReading.Stopped), monitor.readRam(root, appPid = 1))
            File(root, "2").mkdirs()
            assertEquals(MonitorSnapshot(RamReading.Resident(1), RamReading.Unavailable, RamReading.Unavailable), monitor.readRam(root, appPid = 1))
            File(root, "2/cmdline").writeText("node\u0000/opt/mybot/host.mjs\u0000")
            assertEquals(MonitorSnapshot(RamReading.Resident(1), RamReading.Stopped, RamReading.Unavailable), monitor.readRam(root, appPid = 1))
        } finally {
            root.deleteRecursively()
        }
    }
}
