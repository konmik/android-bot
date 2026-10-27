package com.zoffl.mybot.ui.settings.appinformation

import kotlinx.coroutines.ensureActive
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.zoffl.mybot.monitor.DiskReading
import com.zoffl.mybot.monitor.DiskSnapshot
import com.zoffl.mybot.monitor.MonitorSnapshot
import com.zoffl.mybot.monitor.RamReading
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlin.math.roundToLong

internal data class UsageRow(val label: String, val value: String)

internal data class AppInformationUiState(val snapshot: MonitorSnapshot? = null, val disk: DiskSnapshot? = null)

internal class AppInformationViewModel(
    service: AppStateService,
    private val loadMonitor: suspend () -> MonitorSnapshot,
    private val loadDiskUsage: suspend () -> DiskSnapshot,
    private val awaitMonitorTick: suspend () -> Unit,
    private val operationScope: CoroutineScope? = null,
) : ViewModel() {
    val appState = service.state
    private val mutableState = MutableStateFlow(AppInformationUiState())
    val state = mutableState.asStateFlow()
    private var snapshot: MonitorSnapshot?
        get() = state.value.snapshot
        set(value) { mutableState.value = state.value.copy(snapshot = value) }
    private var disk: DiskSnapshot?
        get() = state.value.disk
        set(value) { mutableState.value = state.value.copy(disk = value) }

    private val scope get() = operationScope ?: viewModelScope
    private var resumed = false
    private var active = appState.value.settings.page == SettingsDestination.AppInformation()
    private var ramJob: Job? = null
    private var diskJob: Job? = null
    private val observationJob = scope.launch {
        appState.map { it.settings.page == SettingsDestination.AppInformation() }.distinctUntilChanged().collect {
            active = it
            updateMonitoring()
        }
    }

    fun setResumed(value: Boolean) {
        resumed = value
        updateMonitoring()
    }

    private fun updateMonitoring() {
        if (!resumed || !active) {
            stopMonitoring()
            return
        }
        if (ramJob == null) ramJob = scope.launch { observeRam() }
        if (diskJob == null) diskJob = scope.launch { loadDisk() }
    }

    private fun stopMonitoring() {
        ramJob?.cancel()
        diskJob?.cancel()
        ramJob = null
        diskJob = null
    }

    fun ramRows(snapshot: MonitorSnapshot?) = listOf("App" to snapshot?.app, "Pi" to snapshot?.pi, "Other" to snapshot?.other).map { (label, reading) ->
            UsageRow(label, when (reading) {
                is RamReading.Resident -> {
                    val tenths = (reading.kibibytes / 102.4).roundToLong()
                    "${tenths / 10}.${tenths % 10} MiB"
                }
                RamReading.Stopped -> "Stopped"
                RamReading.Unavailable -> "Unavailable"
                null -> "Loading"
            })
        }
    fun diskRows(disk: DiskSnapshot?) = listOf("Bots" to disk?.bots, "Pi" to disk?.pi, "Sandbox" to disk?.sandbox, "Other" to disk?.other).map { (label, reading) ->
            UsageRow(label, when (reading) {
                is DiskReading.Used -> {
                    val tenths = (reading.bytes / 104857.6).roundToLong()
                    "${tenths / 10}.${tenths % 10} MiB"
                }
                DiskReading.Unavailable -> "Unavailable"
                null -> "Loading"
            })
        }

    fun versionLabel(version: String?) = version ?: "Unavailable"

    private suspend fun observeRam() {
        while (currentCoroutineContext().isActive) {
            val loaded = try { loadMonitor() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { MonitorSnapshot() }
            currentCoroutineContext().ensureActive()
            snapshot = loaded
            awaitMonitorTick()
        }
    }

    private suspend fun loadDisk() {
        val loaded = try { loadDiskUsage() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { DiskSnapshot() }
        currentCoroutineContext().ensureActive()
        disk = loaded
    }

    override fun onCleared() {
        observationJob.cancel()
        stopMonitoring()
    }
}
