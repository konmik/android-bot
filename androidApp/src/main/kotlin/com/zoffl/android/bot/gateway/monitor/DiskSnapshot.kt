package com.zoffl.android.bot.gateway.monitor

data class DiskSnapshot(
    val bots: DiskReading = DiskReading.Unavailable,
    val pi: DiskReading = DiskReading.Unavailable,
    val sandbox: DiskReading = DiskReading.Unavailable,
    val other: DiskReading = DiskReading.Unavailable,
)

data class ProjectDiskSnapshot(
    val folder: DiskReading = DiskReading.Unavailable,
    val session: DiskReading = DiskReading.Unavailable,
    val images: DiskReading = DiskReading.Unavailable,
)

sealed interface DiskReading {
    data class Used(val bytes: Long) : DiskReading
    data object Unavailable : DiskReading
}
