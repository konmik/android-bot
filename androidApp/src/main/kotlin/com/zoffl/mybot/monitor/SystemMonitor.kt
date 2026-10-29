package com.zoffl.mybot.monitor
import kotlinx.coroutines.delay

interface SystemMonitor {
    suspend fun ram(): MonitorSnapshot
    suspend fun disk(): DiskSnapshot
    suspend fun awaitTick()
}

class DeviceSystemMonitor(private val process: ProcessMonitor, private val storage: DiskMonitor) : SystemMonitor {
    override suspend fun awaitTick() { delay(2_000) }
    override suspend fun ram() = process.load()
    override suspend fun disk() = storage.load()
}
