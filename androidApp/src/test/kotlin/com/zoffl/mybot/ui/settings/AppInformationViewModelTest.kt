package com.zoffl.mybot.ui.settings

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.fixtures.fixtureInformation
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.mybot.gateway.monitor.DiskReading
import com.zoffl.mybot.gateway.monitor.DiskSnapshot
import com.zoffl.mybot.gateway.monitor.MonitorSnapshot
import com.zoffl.mybot.gateway.monitor.RamReading
import com.zoffl.mybot.ui.settings.appinformation.UsageRow
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppInformationViewModelTest {
    private class MonitorScenario {
        var readRam: suspend () -> MonitorSnapshot = { MonitorSnapshot() }
        var readDisk: suspend () -> DiskSnapshot = { DiskSnapshot() }
        val waitFirstCalls = mutableListOf<Boolean>()
        val mock = mockk<DeviceSystemMonitor> {
            every { observeRam(any<Boolean>()) } answers {
                val waitFirst = firstArg<Boolean>()
                waitFirstCalls.add(waitFirst)
                flow {
                    if (waitFirst) delay(2.seconds)
                    while (currentCoroutineContext().isActive) {
                        val snapshot = readRam()
                        currentCoroutineContext().ensureActive()
                        emit(snapshot)
                        delay(2.seconds)
                    }
                }
            }
            coEvery { disk() } coAnswers { readDisk() }
        }
    }

    @Test
    fun pollingRetainsReadingsWhilePausedAndWaitsBeforeNextSampleOnResume() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            var loads = 0
            var diskLoads = 0
            val monitor = MonitorScenario()
            monitor.readRam = {
                loads++
                MonitorSnapshot(app = RamReading.Resident(loads * 1024L))
            }
            monitor.readDisk = { diskLoads++; DiskSnapshot() }
            val model = fixtureInformation(null, monitor.mock)
            store.put("information", model)
            runCurrent()
            assertEquals(1, diskLoads)
            assertEquals(0, loads)
            val first = launch { model.observeRam() }
            runCurrent()
            assertEquals(false, model.state.value.ramLoading)
            assertEquals("1.0 MiB", model.state.value.ramRows.first().value)
            assertEquals(1, loads)
            assertEquals(1, diskLoads)
            advanceTimeBy(2000)
            runCurrent()
            assertEquals(2, loads)
            first.cancel()
            advanceTimeBy(4000)
            runCurrent()
            assertEquals(2, loads)
            assertEquals("2.0 MiB", model.state.value.ramRows.first().value)
            val resumed = launch { model.observeRam() }
            runCurrent()
            assertEquals(2, loads)
            assertEquals(1, diskLoads)
            advanceTimeBy(2000)
            runCurrent()
            assertEquals(3, loads)
            assertEquals(1, diskLoads)
            assertEquals(listOf(false, true), monitor.waitFirstCalls)
            resumed.cancel()
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun immutableVersionRemainsAvailableWithTheCurrentReadings() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val monitor = MonitorScenario().apply { readRam = { MonitorSnapshot(app = RamReading.Resident(1024)) } }
            val model = fixtureInformation("1.0", monitor.mock)
            store.put("information", model)
            val polling = launch { model.observeRam() }
            runCurrent()
            val previous = model.state.value
            runCurrent()
            assertEquals("1.0", previous.version)
            assertEquals("1.0", model.state.value.version)
            assertEquals(previous.ramRows, model.state.value.ramRows)
            assertEquals(previous.diskRows, model.state.value.diskRows)
            polling.cancel()
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun pausingStopsRamObservationButKeepsItsDiskLoad() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val monitor = MonitorScenario()
            var ramCancelled = false
            var diskFinished = false
            monitor.readRam = {
                try { awaitCancellation() } finally { ramCancelled = true }
            }
            val reading = CompletableDeferred<DiskSnapshot>()
            monitor.readDisk = { try { reading.await() } finally { diskFinished = true } }
            val model = fixtureInformation(null, monitor.mock)
            store.put("information", model)
            val polling = launch { model.observeRam() }
            runCurrent()
            polling.cancel()
            runCurrent()
            assertTrue(ramCancelled)
            assertFalse(diskFinished)
            assertTrue(model.state.value.ramLoading)
            assertTrue(model.state.value.diskLoading)
            reading.complete(DiskSnapshot(bots = DiskReading.Used(1048576)))
            runCurrent()
            assertTrue(diskFinished)
            assertFalse(model.state.value.diskLoading)
            assertEquals("1.0 MiB", model.state.value.diskRows.first().value)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun exposesFormattedUsageRowsAndDistinguishesLoadingFromUnavailable() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val ramReady = CompletableDeferred<MonitorSnapshot>()
            val diskReady = CompletableDeferred<DiskSnapshot>()
            val monitor = MonitorScenario().apply {
                readRam = { ramReady.await() }
                readDisk = { diskReady.await() }
            }
            val model = fixtureInformation(null, monitor.mock)
            store.put("information", model)
            assertEquals("Unavailable", model.state.value.version)
            assertTrue(model.state.value.ramLoading)
            assertTrue(model.state.value.diskLoading)
            assertEquals(listOf(UsageRow("App", ""), UsageRow("Runtime", ""), UsageRow("Other", "")), model.state.value.ramRows)
            assertEquals(listOf(UsageRow("Bots", ""), UsageRow("Runtime", ""), UsageRow("Sandbox", ""), UsageRow("Other", "")), model.state.value.diskRows)
            val polling = launch { model.observeRam() }
            runCurrent()
            ramReady.complete(MonitorSnapshot(app = RamReading.Resident(1536), pi = RamReading.Stopped))
            diskReady.complete(DiskSnapshot(bots = DiskReading.Used(1572864), sandbox = DiskReading.Used(0), other = DiskReading.Used(2097152)))
            runCurrent()
            assertFalse(model.state.value.ramLoading)
            assertFalse(model.state.value.diskLoading)
            assertEquals(listOf("1.5 MiB", "Stopped", "Unavailable"), model.state.value.ramRows.map { it.value })
            assertEquals(listOf("1.5 MiB", "Unavailable", "0.0 MiB", "2.0 MiB"), model.state.value.diskRows.map { it.value })
            polling.cancel()
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun diskFailurePublishesUnavailableRows() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val monitor = MonitorScenario().apply {
                readDisk = { throw IllegalStateException("Disk unavailable") }
            }
            val model = fixtureInformation("2.3", monitor.mock)
            store.put("information", model)
            runCurrent()
            assertEquals("2.3", model.state.value.version)
            assertFalse(model.state.value.diskLoading)
            assertEquals(listOf("Unavailable", "Unavailable", "Unavailable", "Unavailable"), model.state.value.diskRows.map { it.value })
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun destroyingTheEntryCancelsDiskLoadWithoutPublishingAFailedReading() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        var diskCancelled = false
        val monitor = MonitorScenario().apply {
            readDisk = { try { awaitCancellation() } finally { diskCancelled = true } }
        }
        try {
            val model = fixtureInformation("1.0", monitor.mock)
            store.put("information", model)
            runCurrent()
            store.clear()
            runCurrent()
            assertTrue(diskCancelled)
            assertTrue(model.state.value.ramLoading)
            assertTrue(model.state.value.diskLoading)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}
