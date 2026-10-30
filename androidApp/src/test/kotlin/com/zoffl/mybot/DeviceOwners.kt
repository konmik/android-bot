package com.zoffl.mybot

import com.zoffl.mybot.device.AdbConnection
import com.zoffl.mybot.device.AdbInputLeases
import com.zoffl.mybot.device.AdbSetup
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.device.DeviceOwnerPolicies
import com.zoffl.mybot.device.HiddenApps
import kotlinx.coroutines.CoroutineDispatcher

class DeviceTestOwners(ioDispatcher: CoroutineDispatcher) {
    private val policies = DeviceOwnerPolicies()
    private val connection = AdbConnection(AdbInputLeases(), ioDispatcher)
    val hiddenApps = HiddenApps(connection, policies)
    val deviceControl = DeviceControl(connection, AdbSetup(connection, ioDispatcher), hiddenApps, policies, ioDispatcher)
}

fun testDeviceControl(ioDispatcher: CoroutineDispatcher): DeviceControl = DeviceTestOwners(ioDispatcher).deviceControl
