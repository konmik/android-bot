package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.ui.AppStateService

import com.zoffl.mybot.monitor.MonitorSnapshot
import com.zoffl.mybot.monitor.RamReading
import com.zoffl.mybot.ui.settings.appinformation.AppInformationViewModel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AppInformationViewModelTest {
    @Test
    fun pollingUsesTheCallerClockAndStopsWhenItsObserverLeaves() = runTest {
        val model = AppInformationViewModel(AppStateService())
        var loads = 0
        val observer = backgroundScope.launch {
            model.observeRam {
                loads++
                if (loads == 1) MonitorSnapshot(app = RamReading.Resident(1024)) else MonitorSnapshot(app = RamReading.Unavailable)
            }
        }
        runCurrent()
        assertEquals("1.0 MiB", model.ramRows(model.state.value.snapshot).first().value)
        advanceTimeBy(2000)
        runCurrent()
        assertEquals(2, loads)
        assertEquals("Unavailable", model.ramRows(model.state.value.snapshot).first().value)
        observer.cancelAndJoin()
        advanceTimeBy(4000)
        runCurrent()
        assertEquals(2, loads)
    }
}
