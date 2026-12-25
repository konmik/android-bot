package com.zoffl.android.bot.monitor

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.android.bot.gateway.monitor.DiskReading
import com.zoffl.android.bot.gateway.monitor.DiskSnapshot
import com.zoffl.android.bot.gateway.monitor.MonitorSnapshot
import com.zoffl.android.bot.gateway.monitor.RamReading
import com.zoffl.android.bot.result.assertSuccess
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
                mockk(),
                mockDispatchers(dispatcher),
            )
            assertEquals(
                DiskSnapshot(DiskReading.Used(0), DiskReading.Used(0), DiskReading.Used(0), DiskReading.Used(0)),
                monitor.disk().assertSuccess(),
            )
            val readings = mutableListOf<MonitorSnapshot>()
            val observation = launch {
                monitor.observeRam().collect { readings.add(it.assertSuccess()) }
            }
            runCurrent()
            assertEquals(1, readings.size)
            assertTrue(readings[0].app is RamReading.Resident)
            advanceTimeBy(1_999)
            runCurrent()
            assertEquals(1, readings.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, readings.size)
            assertTrue(readings[1].app is RamReading.Resident)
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
