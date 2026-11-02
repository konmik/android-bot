package com.zoffl.mybot.ui.settings

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.gateway.monitor.DiskSnapshot
import com.zoffl.mybot.gateway.monitor.MonitorSnapshot
import com.zoffl.mybot.gateway.monitor.RamReading
import com.zoffl.mybot.gateway.monitor.SystemMonitor
import com.zoffl.mybot.ui.settings.appinformation.AppInformationViewModel
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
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
    fun aNativeRamReadReturningAfterTheEntryClosesCannotPublishAStaleReading() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val pending = CompletableDeferred<Continuation<MonitorSnapshot>>()
        val monitor = object : SystemMonitor {
            override suspend fun ram(): MonitorSnapshot = suspendCoroutine { pending.complete(it) }
            override suspend fun disk() = DiskSnapshot()
            override suspend fun awaitTick() = awaitCancellation()
        }
        try {
            val model = AppInformationViewModel("1.0", monitor)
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
