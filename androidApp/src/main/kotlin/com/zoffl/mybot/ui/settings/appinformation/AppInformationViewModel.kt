package com.zoffl.mybot.ui.settings.appinformation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.monitor.AndroidAppVersion
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.mybot.gateway.monitor.DiskReading
import com.zoffl.mybot.gateway.monitor.DiskSnapshot
import com.zoffl.mybot.gateway.monitor.MonitorSnapshot
import com.zoffl.mybot.gateway.monitor.RamReading
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.stateful
import kotlin.math.roundToLong
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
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
        reduce = { result ->
            val snapshot = result.getOrElse { MonitorSnapshot() }
            copy(ram = UsageSectionState.Loaded(formatRamRows(snapshot)))
        },
        combined = monitor.observeRam(waitFirst = false),
    )
    val state: StateFlow<AppInformationUiState> = stateful.state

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
            is RamReading.Resident -> formatMib(reading.kibibytes / 102.4)
            RamReading.Stopped -> "Stopped"
            RamReading.Unavailable -> "Unavailable"
            null -> ""
        })
    }

private fun formatDiskRows(disk: DiskSnapshot?): List<UsageRow> =
    listOf("Bots" to disk?.bots, "Runtime" to disk?.pi, "Sandbox" to disk?.sandbox, "Other" to disk?.other).map { (label, reading) ->
        UsageRow(label, when (reading) {
            is DiskReading.Used -> formatMib(reading.bytes / 104857.6)
            DiskReading.Unavailable -> "Unavailable"
            null -> ""
        })
    }

private fun formatMib(tenthsOfMib: Double): String {
    val tenths = tenthsOfMib.roundToLong()
    return "${tenths / 10}.${tenths % 10} MiB"
}
