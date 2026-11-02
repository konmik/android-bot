package com.zoffl.mybot.monitor

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.mybot.gateway.monitor.DiskMonitor
import com.zoffl.mybot.gateway.monitor.DiskReading
import com.zoffl.mybot.gateway.monitor.DiskSnapshot
import com.zoffl.mybot.gateway.monitor.ProcessMonitor
import com.zoffl.mybot.gateway.monitor.RamReading

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceSystemMonitorTest {
    @Test
    fun refreshReadsCurrentUsageAndWaitingForTheNextRefreshCanBeCancelled() = runTest {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "system-monitor-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val app = File(root, "proc/1").apply { mkdirs() }
            val status = File(app, "status").apply { writeText("VmRSS: 5 kB\n") }
            val dispatcher = StandardTestDispatcher(testScheduler)
            val monitor = DeviceSystemMonitor(
                ProcessMonitor(File(root, "proc"), appPid = 1, ioDispatcher = dispatcher),
                DiskMonitor(File(root, "missing-data"), ioDispatcher = dispatcher),
            )
            assertEquals(RamReading.Resident(5), monitor.ram().app)
            assertEquals(DiskSnapshot(DiskReading.Used(0), DiskReading.Used(0),
                DiskReading.Used(0), DiskReading.Used(0)), monitor.disk())
            val tick = async { monitor.awaitTick() }
            runCurrent()
            advanceTimeBy(1_999)
            assertFalse(tick.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(tick.isCompleted)
            status.writeText("VmRSS: 9 kB\n")
            assertEquals(RamReading.Resident(9), monitor.ram().app)
            val cancelledTick = async { monitor.awaitTick() }
            runCurrent()
            cancelledTick.cancelAndJoin()
            assertTrue(cancelledTick.isCancelled)
        } finally {
            root.deleteRecursively()
        }
    }
}
