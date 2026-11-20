package com.zoffl.mybot.ui.settings

import io.mockk.mockk
import io.mockk.coEvery

import com.zoffl.mybot.fixtures.fixtureInformation
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.gateway.monitor.DiskSnapshot
import com.zoffl.mybot.gateway.monitor.MonitorSnapshot
import com.zoffl.mybot.gateway.monitor.RamReading
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppInformationCancellationTest {
    @Test
    fun cancellationBetweenTicksStopsPollingAndKeepsTheLastReading() = runTest {
        var reads = 0
        val snapshot = MonitorSnapshot(app = RamReading.Resident(1024))
        val monitor = mockk<DeviceSystemMonitor> {
            coEvery { ram() } coAnswers {  reads++; return@coAnswers snapshot }
            coEvery { disk() } coAnswers {  DiskSnapshot() }
            coEvery { awaitTick() } coAnswers {  currentCoroutineContext().cancel() }
        }
        val model = fixtureInformation("1.0", monitor, backgroundScope)
        model.setResumed(true)
        runCurrent()
        assertEquals(1, reads)
        assertEquals(snapshot, model.state.value.snapshot)
        model.setResumed(false)
        model.setResumed(true)
        runCurrent()
        assertEquals(1, reads)
        assertEquals(snapshot, model.state.value.snapshot)
    }

    @Test
    fun aNativeRamReadReturningAfterTheEntryClosesCannotPublishAStaleReading() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val pending = CompletableDeferred<Continuation<MonitorSnapshot>>()
        val monitor = mockk<DeviceSystemMonitor> {
            coEvery { ram() } coAnswers {  suspendCoroutine { pending.complete(it) } }
            coEvery { disk() } coAnswers {  DiskSnapshot() }
            coEvery { awaitTick() } coAnswers {  awaitCancellation() }
        }
        try {
            val model = fixtureInformation("1.0", monitor)
            store.put("information", model)
            model.setResumed(true)
            runCurrent()
            store.clear()
            pending.await().resume(MonitorSnapshot(app = RamReading.Resident(2048)))
            runCurrent()
            assertNull(model.state.value.snapshot)
            assertEquals("1.0", model.state.value.appVersion)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}
