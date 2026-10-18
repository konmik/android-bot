package com.zoffl.mybot.monitor

data class MonitorSnapshot(
    val app: RamReading = RamReading.Unavailable,
    val proot: RamReading = RamReading.Unavailable,
    val pi: RamReading = RamReading.Unavailable,
)

sealed interface RamReading {
    data class Resident(val kibibytes: Long) : RamReading
    data object Stopped : RamReading
    data object Unavailable : RamReading
}
