package com.zoffl.mybot.gateway.monitor
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds

class DeviceSystemMonitor(private val process: ProcessMonitor, private val storage: DiskMonitor) {
    suspend fun awaitTick() { delay(2.seconds) }
    suspend fun ram() = process.load()
    suspend fun disk() = storage.load()
}
