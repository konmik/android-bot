package com.zoffl.mybot.monitor

import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessMonitorTest {
    @Test
    fun readsLiveAppResidentMemory() = runBlocking {
        val snapshot = ProcessMonitor().load()
        assertTrue(snapshot.app is RamReading.Resident)
        assertTrue((snapshot.app as RamReading.Resident).kibibytes > 0)
        for (reading in listOf(snapshot.proot, snapshot.pi)) {
            if (reading is RamReading.Resident) assertTrue(reading.kibibytes > 0)
        }
    }

    @Test
    fun separatesAppProotAndPiAndIgnoresOtherNodeProcesses() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val proc = File(context.cacheDir, "monitor-${System.nanoTime()}").apply { mkdirs() }
        fun process(pid: Int, rss: String, vararg arguments: String) {
            File(proc, pid.toString()).apply {
                mkdirs()
                File(this, "status").writeText("Name:\ttest\nVmRSS:\t$rss kB\n")
                File(this, "cmdline").writeText(arguments.joinToString("\u0000") + "\u0000")
            }
        }
        try {
            process(1, "2048", "com.zoffl.mybot")
            process(2, "512", "/native/libproot_exec.so", "/usr/local/bin/node", "/opt/mybot/worker.mjs")
            process(3, "4096", "/usr/local/bin/node", "--import", "resolver.ts", "/opt/mybot/worker.mjs")
            process(4, "1024", "/native/libproot_exec.so")
            process(5, "999999", "/usr/local/bin/node", "/workspace/server.mjs")
            process(6, "999999", "/bin/sh", "-c", "node /opt/mybot/worker.mjs")
            val snapshot = ProcessMonitor(proc, appPid = 1).load()
            assertEquals(MonitorSnapshot(RamReading.Resident(2048), RamReading.Resident(1536), RamReading.Resident(4096)), snapshot)
            assertEquals(MonitorSnapshot(RamReading.Resident(2048), RamReading.Stopped, RamReading.Stopped),
                ProcessMonitor(proc, appPid = 1, appUid = Process.myUid() + 1).load())
            File(proc, "3/status").writeText("VmRSS:\tinvalid kB\n")
            assertEquals(RamReading.Unavailable, ProcessMonitor(proc, appPid = 1).load().pi)
            File(proc, "3/cmdline").delete()
            assertEquals(RamReading.Unavailable, ProcessMonitor(proc, appPid = 1).load().proot)
        } finally {
            proc.deleteRecursively()
        }
    }
}
