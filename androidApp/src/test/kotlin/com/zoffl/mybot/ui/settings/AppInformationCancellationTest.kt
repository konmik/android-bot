package com.zoffl.mybot.ui.settings

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.R
import com.zoffl.mybot.fixtures.fixtureInformation
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.mybot.gateway.monitor.DiskSnapshot
import com.zoffl.mybot.gateway.monitor.MonitorSnapshot
import com.zoffl.mybot.gateway.monitor.RamReading
import com.zoffl.mybot.ui.settings.appinformation.UsageSectionState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.UiText
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppInformationCancellationTest {
    @Test
    fun cancellationBetweenTicksStopsPollingAndKeepsTheLastReading() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            var reads = 0
            val snapshot = MonitorSnapshot(app = RamReading.Resident(1024))
            val monitor = mockk<DeviceSystemMonitor> {
                every { observeRam(any<Boolean>()) } answers {
                    flow {
                        reads++
                        emit(Result.Success(snapshot))
                        currentCoroutineContext().cancel()
                    }
                }
                coEvery { disk() } coAnswers { Result.Success(DiskSnapshot()) }
            }
            val model = fixtureInformation("1.0", monitor)
            store.put("information", model)
            val polling = launch { model.ramUpdates.collect {} }
            runCurrent()
            assertEquals(1, reads)
            assertEquals(UiText.Resource(R.string.usage_mib, listOf("1", "0")), assertIs<UsageSectionState.Loaded>(model.state.value.ram).rows.first().value)
            polling.cancel()
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aNativeRamReadReturningAfterObservationCancelsCannotPublishAStaleReading() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val pending = CompletableDeferred<Continuation<Result<MonitorSnapshot, String>>>()
        val monitor = mockk<DeviceSystemMonitor> {
            every { observeRam(any<Boolean>()) } returns flow {
                emit(suspendCoroutine { pending.complete(it) })
            }
            coEvery { disk() } coAnswers { Result.Success(DiskSnapshot()) }
        }
        try {
            val model = fixtureInformation("1.0", monitor)
            store.put("information", model)
            val polling = launch { model.ramUpdates.collect {} }
            runCurrent()
            polling.cancel()
            store.clear()
            pending.await().resume(Result.Success(MonitorSnapshot(app = RamReading.Resident(2048))))
            runCurrent()
            assertIs<UsageSectionState.Loading>(model.state.value.ram)
            assertEquals(UiText.Literal("1.0"), model.state.value.version)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}
