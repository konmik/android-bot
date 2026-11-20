package com.zoffl.mybot.ui.settings.appinformation

import kotlinx.coroutines.ensureActive
import com.zoffl.mybot.gateway.monitor.AndroidAppVersion
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import com.zoffl.mybot.gateway.monitor.DiskReading
import com.zoffl.mybot.gateway.monitor.DiskSnapshot
import com.zoffl.mybot.gateway.monitor.MonitorSnapshot
import com.zoffl.mybot.gateway.monitor.RamReading
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlin.math.roundToLong
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor

data class UsageRow(val label: String, val value: String)

data class AppInformationUiState(
    val snapshot: MonitorSnapshot? = null, val disk: DiskSnapshot? = null, val appVersion: String? = null,
)

class AppInformationViewModel(
    appVersion: AndroidAppVersion,
    private val monitor: DeviceSystemMonitor,
    private val operationScope: CoroutineScope? = null,
) : ViewModel() {
    constructor(appVersion: AndroidAppVersion, monitor: DeviceSystemMonitor) : this(appVersion, monitor, null)

    private val mutableState = MutableStateFlow(AppInformationUiState(appVersion = appVersion.read()))
    val state = mutableState.asStateFlow()
    private val scope get() = operationScope ?: viewModelScope

    private var ramJob: Job? = null
    private val diskJob = scope.launch {
        val disk = captureResult({ Unit }) { monitor.disk() }.getOrElse { DiskSnapshot() }
        currentCoroutineContext().ensureActive()
        mutableState.update { it.copy(disk = disk) }
    }

    fun setResumed(resumed: Boolean) {
        if (resumed) {
            if (ramJob == null) ramJob = scope.launch { observeRam() }
        } else {
            stopMonitoring()
        }
    }

    private fun stopMonitoring() {
        ramJob?.cancel()
        ramJob = null
    }

    fun ramRows(snapshot: MonitorSnapshot?) = listOf("App" to snapshot?.app, "Runtime" to snapshot?.pi, "Other" to snapshot?.other).map { (label, reading) ->
            UsageRow(label, when (reading) {
                is RamReading.Resident -> {
                    val tenths = (reading.kibibytes / 102.4).roundToLong()
                    "${tenths / 10}.${tenths % 10} MiB"
                }
                RamReading.Stopped -> "Stopped"
                RamReading.Unavailable -> "Unavailable"
                null -> ""
            })
        }
    fun diskRows(disk: DiskSnapshot?) = listOf("Bots" to disk?.bots, "Runtime" to disk?.pi, "Sandbox" to disk?.sandbox, "Other" to disk?.other).map { (label, reading) ->
            UsageRow(label, when (reading) {
                is DiskReading.Used -> {
                    val tenths = (reading.bytes / 104857.6).roundToLong()
                    "${tenths / 10}.${tenths % 10} MiB"
                }
                DiskReading.Unavailable -> "Unavailable"
                null -> ""
            })
        }

    fun versionLabel(version: String?) = version ?: "Unavailable"

    private suspend fun observeRam() {
        if (state.value.snapshot != null) monitor.awaitTick()
        while (currentCoroutineContext().isActive) {
            val loaded = try { monitor.ram() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { MonitorSnapshot() }
            currentCoroutineContext().ensureActive()
            mutableState.update { it.copy(snapshot = loaded) }
            monitor.awaitTick()
        }
    }

    override fun onCleared() {
        stopMonitoring()
        diskJob.cancel()
    }
}
