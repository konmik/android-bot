package com.zoffl.mybot.ui.settings

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.fixtures.fixtureInformation
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.mybot.gateway.monitor.DiskSnapshot
import com.zoffl.mybot.gateway.monitor.MonitorSnapshot
import com.zoffl.mybot.gateway.monitor.RamReading
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
                    val waitFirst = firstArg<Boolean>()
                    flow {
                        if (waitFirst) {
                            currentCoroutineContext().cancel()
                            return@flow
                        }
                        reads++
                        emit(snapshot)
                        currentCoroutineContext().cancel()
                    }
                }
                coEvery { disk() } coAnswers { DiskSnapshot() }
            }
            val model = fixtureInformation("1.0", monitor)
            store.put("information", model)
            val first = launch { model.observeRam() }
            runCurrent()
            assertEquals(1, reads)
            assertFalse(model.state.value.ramLoading)
            assertEquals("1.0 MiB", model.state.value.ramRows.first().value)
            first.cancel()
            val second = launch { model.observeRam() }
            runCurrent()
            assertEquals(1, reads)
            assertEquals("1.0 MiB", model.state.value.ramRows.first().value)
            second.cancel()
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aNativeRamReadReturningAfterObservationCancelsCannotPublishAStaleReading() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val pending = CompletableDeferred<Continuation<MonitorSnapshot>>()
        val monitor = mockk<DeviceSystemMonitor> {
            every { observeRam(any<Boolean>()) } returns flow {
                emit(suspendCoroutine { pending.complete(it) })
            }
            coEvery { disk() } coAnswers { DiskSnapshot() }
        }
        try {
            val model = fixtureInformation("1.0", monitor)
            store.put("information", model)
            val polling = launch { model.observeRam() }
            runCurrent()
            polling.cancel()
            store.clear()
            pending.await().resume(MonitorSnapshot(app = RamReading.Resident(2048)))
            runCurrent()
            assertTrue(model.state.value.ramLoading)
            assertEquals("1.0", model.state.value.version)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}
