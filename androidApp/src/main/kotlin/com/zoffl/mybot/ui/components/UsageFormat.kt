package com.zoffl.mybot.ui.components

import com.zoffl.mybot.gateway.monitor.DiskReading
import kotlin.math.roundToLong

fun formatMibFromKib(kibibytes: Long): String = formatTenthsOfMib(kibibytes / 102.4)

fun formatDiskReading(reading: DiskReading): String = when (reading) {
    is DiskReading.Used -> formatTenthsOfMib(reading.bytes / 104857.6)
    DiskReading.Unavailable -> "Unavailable"
}

private fun formatTenthsOfMib(tenthsOfMib: Double): String {
    val tenths = tenthsOfMib.roundToLong()
    return "${tenths / 10}.${tenths % 10} MiB"
}
