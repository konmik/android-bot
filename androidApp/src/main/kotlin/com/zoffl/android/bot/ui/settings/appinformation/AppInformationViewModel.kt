package com.zoffl.android.bot.ui.settings.appinformation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.monitor.AndroidAppVersion
import com.zoffl.android.bot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.android.bot.gateway.monitor.DiskSnapshot
import com.zoffl.android.bot.gateway.monitor.MonitorSnapshot
import com.zoffl.android.bot.gateway.monitor.RamReading
import com.zoffl.android.bot.ui.components.formatDiskReading
import com.zoffl.android.bot.ui.components.formatMibFromKib
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.fold
import com.zoffl.android.bot.util.getOrElse
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface RamSectionState {
    data object Loading : RamSectionState
    data class Loaded(
        val app: UiText,
        val runtime: UiText,
        val other: UiText,
    ) : RamSectionState
}

sealed interface DiskSectionState {
    data object Loading : DiskSectionState
    data class Loaded(
        val bots: UiText,
        val runtime: UiText,
        val sandbox: UiText,
        val other: UiText,
    ) : DiskSectionState
}

data class AppInformationUiState(
    val version: UiText? = null,
    val ram: RamSectionState = RamSectionState.Loading,
    val disk: DiskSectionState = DiskSectionState.Loading,
)

class AppInformationViewModel(
    private val appVersion: AndroidAppVersion,
    private val monitor: DeviceSystemMonitor,
) : ViewModel() {
    private val mutableState = MutableStateFlow(AppInformationUiState())
    val state: StateFlow<AppInformationUiState> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            val loadedVersion = appVersion.read().fold(
                onSuccess = { if (it.isBlank()) UiText.Resource(R.string.common_unavailable) else UiText.Literal(it) },
                onFailure = { UiText.Resource(R.string.common_unavailable) },
            )
            currentCoroutineContext().ensureActive()
            mutableState.update { it.copy(version = loadedVersion) }
        }
        viewModelScope.launch {
            val loadedDisk = monitor.disk().getOrElse { DiskSnapshot() }
            currentCoroutineContext().ensureActive()
            mutableState.update { it.copy(disk = formatDiskSection(loadedDisk)) }
        }
    }

    suspend fun observeRam() {
        val waitFirst = mutableState.value.ram is RamSectionState.Loaded
        monitor.observeRam(waitFirst = waitFirst).collect { result ->
            val snapshot = result.getOrElse { MonitorSnapshot() }
            currentCoroutineContext().ensureActive()
            mutableState.update { it.copy(ram = formatRamSection(snapshot)) }
        }
    }
}

private fun formatRamReading(reading: RamReading): UiText = when (reading) {
    is RamReading.Resident -> formatMibFromKib(reading.kibibytes)
    RamReading.Stopped -> UiText.Resource(R.string.app_info_ram_stopped)
    RamReading.Unavailable -> UiText.Resource(R.string.common_unavailable)
}

private fun formatRamSection(snapshot: MonitorSnapshot): RamSectionState.Loaded = RamSectionState.Loaded(
    app = formatRamReading(snapshot.app),
    runtime = formatRamReading(snapshot.pi),
    other = formatRamReading(snapshot.other),
)

private fun formatDiskSection(disk: DiskSnapshot): DiskSectionState.Loaded = DiskSectionState.Loaded(
    bots = formatDiskReading(disk.bots),
    runtime = formatDiskReading(disk.pi),
    sandbox = formatDiskReading(disk.sandbox),
    other = formatDiskReading(disk.other),
)
