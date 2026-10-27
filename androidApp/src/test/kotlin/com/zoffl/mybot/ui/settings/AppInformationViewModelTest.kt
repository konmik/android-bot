package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.ui.AppState
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.monitor.DiskSnapshot
import com.zoffl.mybot.monitor.MonitorSnapshot
import com.zoffl.mybot.monitor.RamReading
import com.zoffl.mybot.ui.settings.appinformation.AppInformationViewModel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AppInformationViewModelTest {
    private fun activeService() = AppStateService(AppState(settings = SettingsUiState(page = SettingsDestination.AppInformation())))

    @Test
    fun pollingUsesTheViewModelsClockAndRetainsReadingsWhilePaused() = runTest {
        var loads = 0
        var diskLoads = 0
        val model = AppInformationViewModel(activeService(), {
            loads++
            MonitorSnapshot(app = RamReading.Resident(loads * 1024L))
        }, { diskLoads++; DiskSnapshot() }, { delay(2.seconds) }, backgroundScope)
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
    fun navigationCancelsPendingLoadsWithoutACompositionCallback() = runTest {
        val service = activeService()
        var ramCancelled = false
        var diskCancelled = false
        val model = AppInformationViewModel(service, {
            try { awaitCancellation() } finally { ramCancelled = true }
        }, {
            try { awaitCancellation() } finally { diskCancelled = true }
        }, { delay(2.seconds) }, backgroundScope)
        model.setResumed(true)
        runCurrent()
        service.update { it.copy(settings = it.settings.copy(page = SettingsDestination.Home())) }
        runCurrent()
        assertTrue(ramCancelled)
        assertTrue(diskCancelled)
    }
}
