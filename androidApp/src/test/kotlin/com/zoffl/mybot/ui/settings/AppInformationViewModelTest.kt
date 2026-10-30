package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.ui.AppState
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.monitor.DiskSnapshot
import com.zoffl.mybot.monitor.MonitorSnapshot
import com.zoffl.mybot.monitor.RamReading
import com.zoffl.mybot.ui.settings.appinformation.AppInformationViewModel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi
import com.zoffl.mybot.monitor.SystemMonitor

@OptIn(ExperimentalCoroutinesApi::class)
class AppInformationViewModelTest {
    private class Monitor : SystemMonitor {
        var readRam: suspend () -> MonitorSnapshot = { MonitorSnapshot() }
        var readDisk: suspend () -> DiskSnapshot = { DiskSnapshot() }
        override suspend fun ram() = readRam()
        override suspend fun disk() = readDisk()
        override suspend fun awaitTick() { delay(2.seconds) }
    }

    @Test
    fun pollingUsesTheViewModelsClockAndRetainsReadingsWhilePaused() = runTest {
        var loads = 0
        var diskLoads = 0
        val monitor = Monitor()
        monitor.readRam = {
            loads++
            MonitorSnapshot(app = RamReading.Resident(loads * 1024L))
        }
        monitor.readDisk = { diskLoads++; DiskSnapshot() }
        val model = AppInformationViewModel(AppStateService(), monitor, backgroundScope)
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
        assertEquals(3, loads)
        assertEquals(2, diskLoads)
    }

    @Test
    fun versionChangesRetainTheCurrentReadings() = runTest {
        val service = AppStateService(AppState(appVersion = "1.0"))
        val monitor = Monitor().apply { readRam = { MonitorSnapshot(app = RamReading.Resident(1024)) } }
        val model = AppInformationViewModel(service, monitor, backgroundScope)
        model.setResumed(true)
        runCurrent()
        val previous = model.state.value
        service.update { it.copy(appVersion = "2.0") }
        runCurrent()
        assertEquals("1.0", previous.appVersion)
        assertEquals("2.0", model.state.value.appVersion)
        assertEquals(previous.snapshot, model.state.value.snapshot)
        assertEquals(previous.disk, model.state.value.disk)
    }

    @Test
    fun pausingTheEntryStopsPollingButKeepsItsDiskLoad() = runTest {
        val monitor = Monitor()
        var ramCancelled = false
        var diskFinished = false
        monitor.readRam = {
            try { awaitCancellation() } finally { ramCancelled = true }
        }
        val reading = CompletableDeferred<DiskSnapshot>()
        monitor.readDisk = { try { reading.await() } finally { diskFinished = true } }
        val model = AppInformationViewModel(AppStateService(), monitor, backgroundScope)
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
}
