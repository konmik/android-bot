package com.zoffl.mybot.monitor

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.mybot.gateway.monitor.DiskReading
import com.zoffl.mybot.gateway.monitor.DiskSnapshot
import com.zoffl.mybot.gateway.monitor.MonitorSnapshot
import com.zoffl.mybot.gateway.monitor.RamReading
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceSystemMonitorTest {
    @Test
    fun observeRamStreamsCurrentUsageOnTwoSecondIntervalAndStopsOnCancel() = runTest {
        val root = File(
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "system-monitor-${UUID.randomUUID()}",
        ).apply { mkdirs() }
        try {
            val app = File(root, "proc/1").apply { mkdirs() }
            val status = File(app, "status").apply { writeText("VmRSS: 5 kB\n") }
            val dispatcher = StandardTestDispatcher(testScheduler)
            val monitor = DeviceSystemMonitor(
                mockk<Context> {
                    every { dataDir } returns File(root, "missing-data")
                    every { applicationInfo } returns ApplicationInfo().apply {
                        sourceDir = File(File(root, "missing-data"), "missing-package").path
                        nativeLibraryDir = sourceDir
                        splitSourceDirs = emptyArray()
                    }
                },
                dispatcher,
            )
            assertEquals(
                DiskSnapshot(DiskReading.Used(0), DiskReading.Used(0), DiskReading.Used(0), DiskReading.Used(0)),
                monitor.disk(),
            )
            val readings = mutableListOf<MonitorSnapshot>()
            val observation = launch {
                monitor.observeRam(File(root, "proc"), appPid = 1).collect { readings.add(it) }
            }
            runCurrent()
            assertEquals(listOf(RamReading.Resident(5)), readings.map { it.app })
            status.writeText("VmRSS: 9 kB\n")
            advanceTimeBy(1_999)
            runCurrent()
            assertEquals(1, readings.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf(RamReading.Resident(5), RamReading.Resident(9)), readings.map { it.app })
            observation.cancelAndJoin()
            assertTrue(observation.isCancelled)
            advanceTimeBy(4_000)
            runCurrent()
            assertEquals(2, readings.size)
        } finally {
            root.deleteRecursively()
        }
    }
}
