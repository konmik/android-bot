package com.zoffl.android.bot.gateway.monitor

data class MonitorSnapshot(
    val app: RamReading = RamReading.Unavailable,
    val other: RamReading = RamReading.Unavailable,
    val pi: RamReading = RamReading.Unavailable,
)

sealed interface RamReading {
    data class Resident(val kibibytes: Long) : RamReading
    data object Stopped : RamReading
    data object Unavailable : RamReading
}
