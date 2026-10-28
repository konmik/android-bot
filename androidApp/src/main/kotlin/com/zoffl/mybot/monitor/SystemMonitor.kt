package com.zoffl.mybot.monitor

interface SystemMonitor {
    suspend fun ram(): MonitorSnapshot
    suspend fun disk(): DiskSnapshot
    suspend fun awaitTick()
}

internal class DeviceSystemMonitor(private val process: ProcessMonitor, private val storage: DiskMonitor) : SystemMonitor {
    override suspend fun awaitTick() { kotlinx.coroutines.delay(2_000) }
    override suspend fun ram() = process.load()
    override suspend fun disk() = storage.load()
}
