package com.zoffl.android.bot.monitor

import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.monitor.MonitorSnapshot
import com.zoffl.android.bot.gateway.monitor.RamReading
import com.zoffl.android.bot.gateway.monitor.readProcRam
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ProcessMonitorReadingsTest {
    private suspend fun readRam(proc: File, appPid: Int = Process.myPid(), appUid: Int = Process.myUid()): MonitorSnapshot =
        readProcRam(proc, appPid, appUid)

    @Test
    fun absentProcessDirectoryReportsUnavailableMemory() = runBlocking {
        val missing = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "missing-proc-${UUID.randomUUID()}")
        val reading = readRam(missing, appPid = 1)

        assertEquals(RamReading.Unavailable, reading.app)
        assertEquals(RamReading.Unavailable, reading.pi)
        assertEquals(RamReading.Unavailable, reading.other)
    }

    @Test
    fun memoryUnitsAndWhitespaceAreValidatedWithoutLosingZeroReadings() = runBlocking {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "proc-coverage-${UUID.randomUUID()}")
        val app = File(root, "1").apply { mkdirs() }
        try {
            for (status in listOf("Name: app\nVmRSS:\t0\t kB \t\r\n", "VmRSS: 0 kB")) {
                File(app, "status").writeText(status)
                assertEquals(MonitorSnapshot(RamReading.Resident(0), RamReading.Stopped, RamReading.Stopped), readRam(root, appPid = 1))
            }
            for (status in listOf("No memory field", "VmRSS: 1 MB", "VmRSS: 1 kX", "VmRSS: 1kB", "VmRSS: 1 kB!")) {
                File(app, "status").writeText(status)
                assertEquals(RamReading.Unavailable, readRam(root, appPid = 1).app)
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
            assertEquals(MonitorSnapshot(RamReading.Resident(1), RamReading.Stopped, RamReading.Stopped), readRam(root, appPid = 1))
            File(root, "2").mkdirs()
            assertEquals(MonitorSnapshot(RamReading.Resident(1), RamReading.Unavailable, RamReading.Unavailable), readRam(root, appPid = 1))
            File(root, "2/cmdline").writeText("node\u0000/opt/com.zoffl.android.bot/host.mjs\u0000")
            assertEquals(MonitorSnapshot(RamReading.Resident(1), RamReading.Stopped, RamReading.Unavailable), readRam(root, appPid = 1))
        } finally {
            root.deleteRecursively()
        }
    }
}
