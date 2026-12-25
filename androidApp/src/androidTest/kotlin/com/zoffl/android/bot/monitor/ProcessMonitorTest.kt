package com.zoffl.android.bot.monitor

import com.zoffl.android.bot.fixtures.mockDispatchers
import kotlinx.coroutines.Dispatchers

import android.os.Process
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import androidx.test.filters.LargeTest
import java.lang.Process as JavaProcess
import com.zoffl.android.bot.gateway.monitor.MonitorSnapshot
import com.zoffl.android.bot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.android.bot.gateway.monitor.readProcRam
import io.mockk.mockk
import com.zoffl.android.bot.gateway.monitor.RamReading
import com.zoffl.android.bot.result.assertSuccess

class ProcessMonitorTest {
    private suspend fun readRam(proc: File, appPid: Int = Process.myPid(), appUid: Int = Process.myUid()): MonitorSnapshot =
        readProcRam(proc, appPid, appUid)

    @Test
    fun readsLiveAppResidentMemory() = runBlocking {
        val snapshot = DeviceSystemMonitor(mockk(), mockk(), mockDispatchers(Dispatchers.IO)).ram().assertSuccess()
        assertTrue(snapshot.app is RamReading.Resident)
        assertTrue((snapshot.app as RamReading.Resident).kibibytes > 0)
        for (reading in listOf(snapshot.other, snapshot.pi)) {
            if (reading is RamReading.Resident) assertTrue(reading.kibibytes > 0)
        }
    }

    @Test
    fun separatesAppOtherAndPiWithoutCountingProcessesTwice() = runBlocking {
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
            process(1, "2048", "com.zoffl.android.bot")
            process(2, "512", "/native/libproot_exec.so", "/usr/local/bin/node", "/opt/com.zoffl.android.bot/host.mjs")
            process(3, "4096", "/usr/local/bin/node", "--import", "resolver.ts", "/opt/com.zoffl.android.bot/host.mjs")
            process(4, "1024", "/native/libproot_exec.so")
            process(5, "2048", "/usr/local/bin/node", "/workspace/server.mjs")
            process(6, "4096", "/bin/bash", "-c", "node /opt/com.zoffl.android.bot/host.mjs")
            process(8, "128", "/usr/bin/unknown-command")
            process(9, "256", "com.zoffl.android.bot:service")
            val snapshot = readRam(proc, appPid = 1)
            assertEquals(MonitorSnapshot(RamReading.Resident(2048), RamReading.Resident(8064), RamReading.Resident(4096)), snapshot)
            List(8) { async { readRam(proc, appPid = 1) } }.awaitAll().forEach { assertEquals(snapshot, it) }
            process(7, "256", "node", "/opt/com.zoffl.android.bot/host.mjs")
            assertEquals(RamReading.Resident(4352), readRam(proc, appPid = 1).pi)
            File(proc, "7").deleteRecursively()
            assertEquals(RamReading.Resident(4096), readRam(proc, appPid = 1).pi)
            process(10, "512", "/bin/bash")
            assertEquals(snapshot.copy(other = RamReading.Resident(8576)), readRam(proc, appPid = 1))
            File(proc, "10").deleteRecursively()
            assertEquals(snapshot, readRam(proc, appPid = 1))
            assertEquals(MonitorSnapshot(RamReading.Resident(2048), RamReading.Stopped, RamReading.Stopped),
                readRam(proc, appPid = 1, appUid = Process.myUid() + 1))
            File(proc, "8/status").writeText("VmRSS:\tinvalid kB\n")
            assertEquals(RamReading.Unavailable, readRam(proc, appPid = 1).other)
            assertEquals(RamReading.Resident(4096), readRam(proc, appPid = 1).pi)
            process(8, "128", "/usr/bin/unknown-command")
            File(proc, "3/status").writeText("VmRSS:\tinvalid kB\n")
            assertEquals(RamReading.Unavailable, readRam(proc, appPid = 1).pi)
            assertEquals(RamReading.Resident(8064), readRam(proc, appPid = 1).other)
            File(proc, "3/cmdline").delete()
            assertEquals(RamReading.Unavailable, readRam(proc, appPid = 1).other)
            assertEquals(RamReading.Unavailable, readRam(proc, appPid = 1).pi)
        } finally {
            proc.deleteRecursively()
        }
    }

    @Test
    fun readsAcrossBufferBoundariesAndRejectsPartialOrMalformedReadings() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val proc = File(context.cacheDir, "monitor-${System.nanoTime()}").apply { mkdirs() }
        val app = File(proc, "1").apply { mkdirs() }
        val node = File(proc, "2").apply { mkdirs() }
        File(node, "status").writeText("VmRSS: 4096 kB\n")
        try {
            for (padding in listOf(509, 510, 511, 512, 1023)) {
                File(app, "status").writeText("x".repeat(padding - 1) + "\nVmRSS:" + " ".repeat(1500) + "2048 kB")
                File(node, "cmdline").writeText("/" + "x".repeat(padding) + "/node\u0000" + "x".repeat(1500) + "\u0000/opt/com.zoffl.android.bot/host.mjs\u0000")
                assertEquals(MonitorSnapshot(RamReading.Resident(2048), RamReading.Stopped, RamReading.Resident(4096)), readRam(proc, appPid = 1))
            }
            for (rss in listOf("", "2048", "2048 k", "2048 kB extra", "-1 kB", "9223372036854775808 kB")) {
                File(app, "status").writeText("VmRSS: $rss")
                assertEquals(RamReading.Unavailable, readRam(proc, appPid = 1).app)
            }
            File(app, "status").writeText("VmRSS: 9223372036854775807 kB")
            assertEquals(RamReading.Resident(Long.MAX_VALUE), readRam(proc, appPid = 1).app)
            for (arguments in listOf(
                "node\u0000/opt/com.zoffl.android.bot/host.mjs.extra\u0000",
                "node\u0000prefix/opt/com.zoffl.android.bot/host.mjs\u0000",
                "node\u0000/opt/com.zoffl.android.bot/host.mjs",
                "node-extra\u0000/opt/com.zoffl.android.bot/host.mjs\u0000",
                "libproot_exec.so-extra\u0000",
                "",
                "unknown-command",
            )) {
                File(node, "cmdline").writeText(arguments)
                assertEquals(RamReading.Stopped, readRam(proc, appPid = 1).pi)
                assertEquals(RamReading.Resident(4096), readRam(proc, appPid = 1).other)
            }
            File(node, "cmdline").writeText("/native/" + "x".repeat(1500) + "/libproot_exec.so\u0000")
            assertEquals(RamReading.Resident(4096), readRam(proc, appPid = 1).other)
        } finally {
            proc.deleteRecursively()
        }
    }

    @Test
    @LargeTest
    fun includesLiveChildMemoryOnlyWhileChildExists() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val proc = File(context.cacheDir, "monitor-${System.nanoTime()}").apply { mkdirs() }
        val app = File(proc, Process.myPid().toString()).apply { mkdirs() }
        File(app, "status").writeText("VmRSS: 2048 kB\n")
        var child: JavaProcess? = null
        var link: File? = null
        try {
            val before = readRam(proc)
            assertEquals(RamReading.Stopped, before.other)
            child = ProcessBuilder("/system/bin/sh", "-c", "echo \$\$; read value").start()
            val pid = child.inputStream.bufferedReader().readLine().toInt()
            link = File(proc, pid.toString())
            Os.symlink("/proc/$pid", link.absolutePath)
            val running = readRam(proc)
            assertTrue(running.toString(), running.other is RamReading.Resident)
            assertTrue((running.other as RamReading.Resident).kibibytes > 0)
            assertEquals(before.pi, running.pi)
            child.destroy()
            child.waitFor()
            assertEquals(before, readRam(proc))
        } finally {
            child?.destroy()
            child?.waitFor()
            link?.delete()
            proc.deleteRecursively()
        }
    }
}
