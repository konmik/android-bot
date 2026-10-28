package com.zoffl.mybot.ui.settings.appinformation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.zoffl.mybot.monitor.MonitorSnapshot
import com.zoffl.mybot.monitor.RamReading
import com.zoffl.mybot.monitor.DiskSnapshot
import com.zoffl.mybot.monitor.DiskReading
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.seconds

@Composable
internal fun AppInformationScreen(appVersion: String?, loadMonitor: suspend () -> MonitorSnapshot,
    loadDiskUsage: suspend () -> DiskSnapshot, active: Boolean) {
    var snapshot by remember { mutableStateOf<MonitorSnapshot?>(null) }
    val load by rememberUpdatedState(loadMonitor)
    var disk by remember { mutableStateOf<DiskSnapshot?>(null) }
    val loadDisk by rememberUpdatedState(loadDiskUsage)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, active) {
        if (!active) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshot = null
            while (isActive) {
                snapshot = try {
                    load()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    MonitorSnapshot()
                }
                delay(2.seconds)
            }
        }
    }
    LaunchedEffect(lifecycle, active) {
        if (!active) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            disk = null
            disk = try {
                loadDisk()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                DiskSnapshot()
            }
        }
    }
    SettingsCategory("App") {
        SettingsRow("Version", appVersion ?: "Unavailable")
    }
    SettingsCategory("RAM") {
        for ((label, reading) in listOf("App" to snapshot?.app, "Pi" to snapshot?.pi, "Other" to snapshot?.other)) {
            SettingsRow(label, when (reading) {
                is RamReading.Resident -> {
                    val tenths = (reading.kibibytes / 102.4).roundToLong()
                    "${tenths / 10}.${tenths % 10} MiB"
                }
                RamReading.Stopped -> "Stopped"
                RamReading.Unavailable -> "Unavailable"
                null -> "Loading"
            })
        }
    }
    SettingsCategory("Disk usage") {
        for ((label, reading) in listOf("Bots" to disk?.bots, "Pi" to disk?.pi, "Sandbox" to disk?.sandbox, "Other" to disk?.other)) {
            SettingsRow(label, when (reading) {
                is DiskReading.Used -> {
                    val tenths = (reading.bytes / 104857.6).roundToLong()
                    "${tenths / 10}.${tenths % 10} MiB"
                }
                DiskReading.Unavailable -> "Unavailable"
                null -> "Loading"
            })
        }
    }
}
