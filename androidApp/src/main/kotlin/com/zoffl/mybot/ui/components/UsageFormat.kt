package com.zoffl.mybot.ui.components

import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.monitor.DiskReading
import com.zoffl.mybot.util.UiText
import kotlin.math.roundToLong

fun formatMibFromKib(kibibytes: Long): UiText = formatTenthsOfMib(kibibytes / 102.4)

fun formatDiskReading(reading: DiskReading): UiText = when (reading) {
    is DiskReading.Used -> formatTenthsOfMib(reading.bytes / 104857.6)
    DiskReading.Unavailable -> UiText.Resource(R.string.common_unavailable)
}

private fun formatTenthsOfMib(tenthsOfMib: Double): UiText {
    val tenths = tenthsOfMib.roundToLong()
    return UiText.Resource(R.string.usage_mib, listOf((tenths / 10).toString(), (tenths % 10).toString()))
}
