package com.zoffl.mybot.ui.settings.appinformation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.ensureActive
import androidx.lifecycle.ViewModel
import com.zoffl.mybot.monitor.DiskReading
import com.zoffl.mybot.monitor.DiskSnapshot
import com.zoffl.mybot.monitor.MonitorSnapshot
import com.zoffl.mybot.monitor.RamReading
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.seconds

internal data class UsageRow(val label: String, val value: String)

internal class AppInformationViewModel : ViewModel() {
    private var snapshot by mutableStateOf<MonitorSnapshot?>(null)
    private var disk by mutableStateOf<DiskSnapshot?>(null)

    val ramRows: List<UsageRow>
        get() = listOf("App" to snapshot?.app, "Pi" to snapshot?.pi, "Other" to snapshot?.other).map { (label, reading) ->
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
    val diskRows: List<UsageRow>
        get() = listOf("Bots" to disk?.bots, "Pi" to disk?.pi, "Sandbox" to disk?.sandbox, "Other" to disk?.other).map { (label, reading) ->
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

    suspend fun observeRam(load: suspend () -> MonitorSnapshot) {
        snapshot = null
        while (currentCoroutineContext().isActive) {
            val loaded = try { load() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { MonitorSnapshot() }
            currentCoroutineContext().ensureActive()
            snapshot = loaded
            delay(2.seconds)
        }
    }

    suspend fun loadDisk(load: suspend () -> DiskSnapshot) {
        disk = null
        val loaded = try { load() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { DiskSnapshot() }
        currentCoroutineContext().ensureActive()
        disk = loaded
    }

    fun clear() {
        snapshot = null
        disk = null
    }
}
