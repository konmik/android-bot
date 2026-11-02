package com.zoffl.mybot.gateway.monitor
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds

interface SystemMonitor {
    suspend fun ram(): MonitorSnapshot
    suspend fun disk(): DiskSnapshot
    suspend fun awaitTick()
}

class DeviceSystemMonitor(private val process: ProcessMonitor, private val storage: DiskMonitor) : SystemMonitor {
    override suspend fun awaitTick() { delay(2.seconds) }
    override suspend fun ram() = process.load()
    override suspend fun disk() = storage.load()
}
