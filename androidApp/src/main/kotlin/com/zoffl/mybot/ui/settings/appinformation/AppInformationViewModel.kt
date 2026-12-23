package com.zoffl.mybot.ui.settings.appinformation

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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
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
    private var ramPollingJob: Job? = null
    private val stateful: Stateful<AppInformationUiState> = stateful(
        scope = viewModelScope,
        initial = AppInformationUiState(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<AppInformationUiState> = stateful.state

    init {
        viewModelScope.launch {
            val loadedVersion = appVersion.read().fold(
                onSuccess = { if (it.isBlank()) UiText.Resource(R.string.common_unavailable) else UiText.Literal(it) },
                onFailure = { UiText.Resource(R.string.common_unavailable) },
            )
            currentCoroutineContext().ensureActive()
            stateful.update { copy(version = loadedVersion) }
        }
        viewModelScope.launch {
            val loadedDisk = monitor.disk().getOrElse { DiskSnapshot() }
            currentCoroutineContext().ensureActive()
            stateful.update { copy(disk = formatDiskSection(loadedDisk)) }
        }
    }

    fun startRamPolling() {
        if (ramPollingJob?.isActive == true) return
        val waitFirst = state.value.ram is RamSectionState.Loaded
        lateinit var job: Job
        job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                monitor.observeRam(waitFirst = waitFirst).collect { result ->
                    val snapshot = result.getOrElse { MonitorSnapshot() }
                    currentCoroutineContext().ensureActive()
                    stateful.update { copy(ram = formatRamSection(snapshot)) }
                }
            } finally {
                if (ramPollingJob === job) ramPollingJob = null
            }
        }
        ramPollingJob = job
        job.start()
    }

    fun stopRamPolling() {
        ramPollingJob?.cancel()
        ramPollingJob = null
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
