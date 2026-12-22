package com.zoffl.mybot.ui.settings

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.R
import com.zoffl.mybot.fixtures.fixtureInformation
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.mybot.gateway.monitor.DiskReading
import com.zoffl.mybot.gateway.monitor.DiskSnapshot
import com.zoffl.mybot.gateway.monitor.MonitorSnapshot
import com.zoffl.mybot.gateway.monitor.RamReading
import com.zoffl.mybot.ui.settings.appinformation.UsageRow
import com.zoffl.mybot.ui.settings.appinformation.UsageSectionState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.UiText
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.test.assertIs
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
        var readRam: suspend () -> Result<MonitorSnapshot, String> = { Result.Success(MonitorSnapshot()) }
        var readDisk: suspend () -> Result<DiskSnapshot, String> = { Result.Success(DiskSnapshot()) }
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
    fun pollingRetainsReadingsAndStopsWhenCleared() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            var loads = 0
            var diskLoads = 0
            val monitor = MonitorScenario()
            monitor.readRam = {
                loads++
                Result.Success(MonitorSnapshot(app = RamReading.Resident(loads * 1024L)))
            }
            monitor.readDisk = { diskLoads++; Result.Success(DiskSnapshot()) }
            val model = fixtureInformation(null, monitor.mock)
            store.put("information", model)
            runCurrent()
            assertEquals(0, loads)
            assertEquals(1, diskLoads)
            val first = launch { model.ramUpdates.collect {} }
            runCurrent()
            assertEquals(UiText.Resource(R.string.usage_mib, listOf("1", "0")), assertIs<UsageSectionState.Loaded>(model.state.value.ram).rows.first().value)
            assertEquals(1, loads)
            assertEquals(1, diskLoads)
            advanceTimeBy(2000)
            runCurrent()
            assertEquals(2, loads)
            assertEquals(UiText.Resource(R.string.usage_mib, listOf("2", "0")), assertIs<UsageSectionState.Loaded>(model.state.value.ram).rows.first().value)
            first.cancel()
            advanceTimeBy(4000)
            runCurrent()
            assertEquals(2, loads)
            assertEquals(1, diskLoads)
            assertEquals(UiText.Resource(R.string.usage_mib, listOf("2", "0")), assertIs<UsageSectionState.Loaded>(model.state.value.ram).rows.first().value)
            val resumed = launch { model.ramUpdates.collect {} }
            runCurrent()
            assertEquals(2, loads)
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
            val monitor = MonitorScenario().apply { readRam = { Result.Success(MonitorSnapshot(app = RamReading.Resident(1024))) } }
            val model = fixtureInformation("1.0", monitor.mock)
            store.put("information", model)
            val polling = launch { model.ramUpdates.collect {} }
            runCurrent()
            val previous = model.state.value
            runCurrent()
            assertEquals(UiText.Literal("1.0"), previous.version)
            assertEquals(UiText.Literal("1.0"), model.state.value.version)
            assertEquals(previous.ram, model.state.value.ram)
            assertEquals(previous.disk, model.state.value.disk)
            polling.cancel()
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun pendingRamObservationStillAllowsDiskLoadToComplete() = runTest {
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
            monitor.readDisk = { try { Result.Success(reading.await()) } finally { diskFinished = true } }
            val model = fixtureInformation(null, monitor.mock)
            store.put("information", model)
            val polling = launch { model.ramUpdates.collect {} }
            runCurrent()
            assertFalse(diskFinished)
            assertIs<UsageSectionState.Loading>(model.state.value.ram)
            assertIs<UsageSectionState.Loading>(model.state.value.disk)
            reading.complete(DiskSnapshot(bots = DiskReading.Used(1048576)))
            runCurrent()
            assertTrue(diskFinished)
            assertEquals(UiText.Resource(R.string.usage_mib, listOf("1", "0")), assertIs<UsageSectionState.Loaded>(model.state.value.disk).rows.first().value)
            polling.cancel()
            store.clear()
            runCurrent()
            assertTrue(ramCancelled)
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
                readRam = { Result.Success(ramReady.await()) }
                readDisk = { Result.Success(diskReady.await()) }
            }
            val model = fixtureInformation(null, monitor.mock)
            store.put("information", model)
            assertEquals(UiText.Resource(R.string.common_unavailable), model.state.value.version)
            assertEquals(
                listOf(UsageRow(R.string.app_info_row_app, null), UsageRow(R.string.app_info_row_runtime, null), UsageRow(R.string.app_info_row_other, null)),
                assertIs<UsageSectionState.Loading>(model.state.value.ram).rows,
            )
            assertEquals(
                listOf(UsageRow(R.string.app_info_row_bots, null), UsageRow(R.string.app_info_row_runtime, null), UsageRow(R.string.app_info_row_sandbox, null), UsageRow(R.string.app_info_row_other, null)),
                assertIs<UsageSectionState.Loading>(model.state.value.disk).rows,
            )
            val polling = launch { model.ramUpdates.collect {} }
            runCurrent()
            ramReady.complete(MonitorSnapshot(app = RamReading.Resident(1536), pi = RamReading.Stopped))
            diskReady.complete(DiskSnapshot(bots = DiskReading.Used(1572864), sandbox = DiskReading.Used(0), other = DiskReading.Used(2097152)))
            runCurrent()
            assertEquals(
                listOf(UiText.Resource(R.string.usage_mib, listOf("1", "5")), UiText.Resource(R.string.app_info_ram_stopped), UiText.Resource(R.string.common_unavailable)),
                assertIs<UsageSectionState.Loaded>(model.state.value.ram).rows.map { it.value },
            )
            assertEquals(
                listOf(UiText.Resource(R.string.usage_mib, listOf("1", "5")), UiText.Resource(R.string.common_unavailable), UiText.Resource(R.string.usage_mib, listOf("0", "0")), UiText.Resource(R.string.usage_mib, listOf("2", "0"))),
                assertIs<UsageSectionState.Loaded>(model.state.value.disk).rows.map { it.value },
            )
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
                readDisk = { Result.Failure("Disk unavailable") }
            }
            val model = fixtureInformation("2.3", monitor.mock)
            store.put("information", model)
            runCurrent()
            assertEquals(UiText.Literal("2.3"), model.state.value.version)
            val unavailable = UiText.Resource(R.string.common_unavailable)
            assertEquals(listOf(unavailable, unavailable, unavailable, unavailable), assertIs<UsageSectionState.Loaded>(model.state.value.disk).rows.map { it.value })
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
            readRam = { awaitCancellation() }
            readDisk = { try { awaitCancellation() } finally { diskCancelled = true } }
        }
        try {
            val model = fixtureInformation("1.0", monitor.mock)
            store.put("information", model)
            runCurrent()
            store.clear()
            runCurrent()
            assertTrue(diskCancelled)
            assertIs<UsageSectionState.Loading>(model.state.value.ram)
            assertIs<UsageSectionState.Loading>(model.state.value.disk)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}
