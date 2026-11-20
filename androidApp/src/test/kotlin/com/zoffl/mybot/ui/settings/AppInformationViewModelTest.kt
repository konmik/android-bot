package com.zoffl.mybot.ui.settings

import io.mockk.mockk
import io.mockk.coEvery

import com.zoffl.mybot.fixtures.fixtureInformation
import com.zoffl.mybot.gateway.monitor.DiskSnapshot
import com.zoffl.mybot.gateway.monitor.DiskReading
import com.zoffl.mybot.gateway.monitor.MonitorSnapshot
import com.zoffl.mybot.gateway.monitor.RamReading
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor

@OptIn(ExperimentalCoroutinesApi::class)
class AppInformationViewModelTest {
    private class MonitorScenario {
        var readRam: suspend () -> MonitorSnapshot = { MonitorSnapshot() }
        var readDisk: suspend () -> DiskSnapshot = { DiskSnapshot() }
        val mock = mockk<DeviceSystemMonitor> {
            coEvery { ram() } coAnswers { readRam() }
            coEvery { disk() } coAnswers { readDisk() }
            coEvery { awaitTick() } coAnswers { delay(2.seconds) }
        }
    }

    @Test
    fun pollingUsesTheViewModelsClockAndRetainsReadingsWhilePaused() = runTest {
        var loads = 0
        var diskLoads = 0
        val monitor = MonitorScenario()
        monitor.readRam = {
            loads++
            MonitorSnapshot(app = RamReading.Resident(loads * 1024L))
        }
        monitor.readDisk = { diskLoads++; DiskSnapshot() }
        val model = fixtureInformation(null, monitor.mock, backgroundScope)
        runCurrent()
        assertEquals(1, diskLoads)
        assertEquals(0, loads)
        model.setResumed(true)
        runCurrent()
        assertEquals("1.0 MiB", model.ramRows(model.state.value.snapshot).first().value)
        model.setResumed(true)
        runCurrent()
        assertEquals(1, loads)
        assertEquals(1, diskLoads)
        advanceTimeBy(2000)
        runCurrent()
        assertEquals(2, loads)
        model.setResumed(false)
        advanceTimeBy(4000)
        runCurrent()
        assertEquals(2, loads)
        assertEquals("2.0 MiB", model.ramRows(model.state.value.snapshot).first().value)
        model.setResumed(true)
        runCurrent()
        assertEquals(2, loads)
        assertEquals(1, diskLoads)
        advanceTimeBy(2000)
        runCurrent()
        assertEquals(3, loads)
        assertEquals(1, diskLoads)
    }

    @Test
    fun immutableVersionRemainsAvailableWithTheCurrentReadings() = runTest {
        val version = "1.0"
        val monitor = MonitorScenario().apply { readRam = { MonitorSnapshot(app = RamReading.Resident(1024)) } }
        val model = fixtureInformation(version, monitor.mock, backgroundScope)
        model.setResumed(true)
        runCurrent()
        val previous = model.state.value
        runCurrent()
        assertEquals("1.0", previous.appVersion)
        assertEquals("1.0", model.state.value.appVersion)
        assertEquals(previous.snapshot, model.state.value.snapshot)
        assertEquals(previous.disk, model.state.value.disk)
    }

    @Test
    fun pausingTheEntryStopsPollingButKeepsItsDiskLoad() = runTest {
        val monitor = MonitorScenario()
        var ramCancelled = false
        var diskFinished = false
        monitor.readRam = {
            try { awaitCancellation() } finally { ramCancelled = true }
        }
        val reading = CompletableDeferred<DiskSnapshot>()
        monitor.readDisk = { try { reading.await() } finally { diskFinished = true } }
        val model = fixtureInformation(null, monitor.mock, backgroundScope)
        model.setResumed(true)
        runCurrent()
        model.setResumed(false)
        runCurrent()
        assertTrue(ramCancelled)
        assertFalse(diskFinished)
        val disk = DiskSnapshot()
        reading.complete(disk)
        runCurrent()
        assertTrue(diskFinished)
        assertSame(disk, model.state.value.disk)
    }

    @Test
    fun unavailableReadingsAreDifferentFromAnEntryThatHasNotLoaded() = runTest {
        val model = fixtureInformation(null, MonitorScenario().mock, backgroundScope)
        assertEquals(listOf("", "", ""), model.ramRows(null).map { it.value })
        assertEquals(listOf("", "", "", ""), model.diskRows(null).map { it.value })
        assertEquals(listOf("App", "Runtime", "Other"), model.ramRows(null).map { it.label })
        assertEquals(listOf("Bots", "Runtime", "Sandbox", "Other"), model.diskRows(null).map { it.label })
        assertEquals(listOf("1.5 MiB", "Stopped", "Unavailable"), model.ramRows(
            MonitorSnapshot(app = RamReading.Resident(1536), pi = RamReading.Stopped)).map { it.value })
        assertEquals(listOf("1.5 MiB", "Unavailable", "0.0 MiB", "2.0 MiB"), model.diskRows(
            DiskSnapshot(bots = DiskReading.Used(1572864), sandbox = DiskReading.Used(0), other = DiskReading.Used(2097152))).map { it.value })
        assertEquals("Unavailable", model.versionLabel(null))
        assertEquals("2.3", model.versionLabel("2.3"))
    }

    @Test
    fun monitoringFailuresPublishUnavailableReadingsAndPollingCanRecover() = runTest {
        val monitor = MonitorScenario()
        var reads = 0
        monitor.readRam = {
            if (++reads == 1) throw IllegalStateException("RAM unavailable")
            MonitorSnapshot(pi = RamReading.Stopped)
        }
        monitor.readDisk = { throw IllegalStateException("Disk unavailable") }
        val model = fixtureInformation(null, monitor.mock, backgroundScope)
        model.setResumed(true)
        runCurrent()
        assertEquals(MonitorSnapshot(), model.state.value.snapshot)
        assertEquals(DiskSnapshot(), model.state.value.disk)
        advanceTimeBy(2000)
        runCurrent()
        assertEquals(RamReading.Stopped, model.state.value.snapshot?.pi)
    }

    @Test
    fun destroyingTheEntryCancelsItsMonitorWithoutPublishingAFailedReading() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        var ramCancelled = false
        var diskCancelled = false
        val monitor = MonitorScenario().apply {
            readRam = { try { awaitCancellation() } finally { ramCancelled = true } }
            readDisk = { try { awaitCancellation() } finally { diskCancelled = true } }
        }
        try {
            val model = fixtureInformation("1.0", monitor.mock)
            store.put("information", model)
            model.setResumed(true)
            runCurrent()
            store.clear()
            runCurrent()
            assertTrue(ramCancelled)
            assertTrue(diskCancelled)
            assertEquals(null, model.state.value.snapshot)
            assertEquals(null, model.state.value.disk)
        } finally { store.clear(); Dispatchers.resetMain() }
    }
}
