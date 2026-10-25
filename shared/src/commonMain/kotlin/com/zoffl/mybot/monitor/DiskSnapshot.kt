package com.zoffl.mybot.monitor

data class DiskSnapshot(
    val bots: DiskReading = DiskReading.Unavailable,
    val pi: DiskReading = DiskReading.Unavailable,
    val sandbox: DiskReading = DiskReading.Unavailable,
    val other: DiskReading = DiskReading.Unavailable,
)

sealed interface DiskReading {
    data class Used(val bytes: Long) : DiskReading
    data object Unavailable : DiskReading
}
