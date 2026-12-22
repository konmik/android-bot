package com.zoffl.mybot.ui.settings.appinformation

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.monitor.AndroidAppVersion
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.mybot.gateway.monitor.DiskSnapshot
import com.zoffl.mybot.gateway.monitor.MonitorSnapshot
import com.zoffl.mybot.gateway.monitor.RamReading
import com.zoffl.mybot.ui.components.formatDiskReading
import com.zoffl.mybot.ui.components.formatMibFromKib
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.fold
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

data class UsageRow(@StringRes val labelRes: Int, val value: UiText?)

sealed interface UsageSectionState {
    data class Loading(val rows: List<UsageRow>) : UsageSectionState
    data class Loaded(val rows: List<UsageRow>) : UsageSectionState
}

data class AppInformationUiState(
    val version: UiText = UiText.Resource(R.string.common_unavailable),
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
            val loadedVersion = appVersion.read().fold(
                onSuccess = { UiText.Literal(it) },
                onFailure = { UiText.Resource(R.string.common_unavailable) },
            )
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

private fun formatRamReading(reading: RamReading): UiText = when (reading) {
    is RamReading.Resident -> formatMibFromKib(reading.kibibytes)
    RamReading.Stopped -> UiText.Resource(R.string.app_info_ram_stopped)
    RamReading.Unavailable -> UiText.Resource(R.string.common_unavailable)
}

private fun formatRamRows(snapshot: MonitorSnapshot?): List<UsageRow> = if (snapshot == null) {
    listOf(
        UsageRow(R.string.app_info_row_app, null),
        UsageRow(R.string.app_info_row_runtime, null),
        UsageRow(R.string.app_info_row_other, null),
    )
} else {
    listOf(
        UsageRow(R.string.app_info_row_app, formatRamReading(snapshot.app)),
        UsageRow(R.string.app_info_row_runtime, formatRamReading(snapshot.pi)),
        UsageRow(R.string.app_info_row_other, formatRamReading(snapshot.other)),
    )
}

private fun formatDiskRows(disk: DiskSnapshot?): List<UsageRow> = if (disk == null) {
    listOf(
        UsageRow(R.string.app_info_row_bots, null),
        UsageRow(R.string.app_info_row_runtime, null),
        UsageRow(R.string.app_info_row_sandbox, null),
        UsageRow(R.string.app_info_row_other, null),
    )
} else {
    listOf(
        UsageRow(R.string.app_info_row_bots, formatDiskReading(disk.bots)),
        UsageRow(R.string.app_info_row_runtime, formatDiskReading(disk.pi)),
        UsageRow(R.string.app_info_row_sandbox, formatDiskReading(disk.sandbox)),
        UsageRow(R.string.app_info_row_other, formatDiskReading(disk.other)),
    )
}
