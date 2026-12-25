package com.zoffl.android.bot.ui.settings

import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.R
import com.zoffl.android.bot.fixtures.fixtureInformation
import com.zoffl.android.bot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.android.bot.gateway.monitor.DiskSnapshot
import com.zoffl.android.bot.gateway.monitor.MonitorSnapshot
import com.zoffl.android.bot.gateway.monitor.RamReading
import com.zoffl.android.bot.ui.settings.appinformation.RamSectionState
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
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
            val polling = launch { model.observeRam() }
            runCurrent()
            assertEquals(1, reads)
            assertEquals(UiText.Resource(R.string.usage_mib, listOf("1", "0")), assertIs<RamSectionState.Loaded>(model.state.value.ram).app)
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
            val polling = launch { model.observeRam() }
            runCurrent()
            polling.cancel()
            store.clear()
            pending.await().resume(Result.Success(MonitorSnapshot(app = RamReading.Resident(2048))))
            runCurrent()
            assertIs<RamSectionState.Loading>(model.state.value.ram)
            assertEquals(UiText.Literal("1.0"), model.state.value.version)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}
