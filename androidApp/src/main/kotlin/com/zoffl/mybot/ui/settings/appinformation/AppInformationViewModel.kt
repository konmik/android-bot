package com.zoffl.mybot.ui.settings.appinformation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.monitor.AndroidAppVersion
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.mybot.gateway.monitor.DiskSnapshot
import com.zoffl.mybot.gateway.monitor.MonitorSnapshot
import com.zoffl.mybot.gateway.monitor.RamReading
import com.zoffl.mybot.ui.components.formatDiskReading
import com.zoffl.mybot.ui.components.formatMibFromKib
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

data class UsageRow(val label: String, val value: String)

sealed interface UsageSectionState {
    data class Loading(val rows: List<UsageRow>) : UsageSectionState
    data class Loaded(val rows: List<UsageRow>) : UsageSectionState
}

data class AppInformationUiState(
    val version: String = "Unavailable",
    val ram: UsageSectionState = UsageSectionState.Loading(formatRamRows(null)),
    val disk: UsageSectionState = UsageSectionState.Loading(formatDiskRows(null)),
)

class AppInformationViewModel(
    private val appVersion: AndroidAppVersion,
    private val monitor: DeviceSystemMonitor,
) : ViewModel() {
    private val stateful: Stateful<AppInformationUiState> = stateful(
        scope = viewModelScope,
        initial = AppInformationUiState(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<AppInformationUiState> = stateful.state

    val ramUpdates: Flow<Unit> = flow {
        monitor.observeRam(waitFirst = state.value.ram is UsageSectionState.Loaded).collect { result ->
            val snapshot = result.getOrElse { MonitorSnapshot() }
            stateful.update { copy(ram = UsageSectionState.Loaded(formatRamRows(snapshot))) }
            emit(Unit)
        }
    }

    init {
        viewModelScope.launch {
            val loadedVersion = appVersion.read().getOrElse { "Unavailable" }
            currentCoroutineContext().ensureActive()
            stateful.update { copy(version = loadedVersion) }
        }
        viewModelScope.launch {
            val loadedDisk = monitor.disk().getOrElse { DiskSnapshot() }
            currentCoroutineContext().ensureActive()
            stateful.update { copy(disk = UsageSectionState.Loaded(formatDiskRows(loadedDisk))) }
        }
    }
}

private fun formatRamRows(snapshot: MonitorSnapshot?): List<UsageRow> =
    listOf("App" to snapshot?.app, "Runtime" to snapshot?.pi, "Other" to snapshot?.other).map { (label, reading) ->
        UsageRow(label, when (reading) {
            is RamReading.Resident -> formatMibFromKib(reading.kibibytes)
            RamReading.Stopped -> "Stopped"
            RamReading.Unavailable -> "Unavailable"
            null -> ""
        })
    }

private fun formatDiskRows(disk: DiskSnapshot?): List<UsageRow> =
    listOf("Bots" to disk?.bots, "Runtime" to disk?.pi, "Sandbox" to disk?.sandbox, "Other" to disk?.other).map { (label, reading) ->
        UsageRow(label, reading?.let(::formatDiskReading).orEmpty())
    }
