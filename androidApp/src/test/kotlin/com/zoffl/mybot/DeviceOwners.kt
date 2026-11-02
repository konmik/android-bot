package com.zoffl.mybot

import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.gateway.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.DeviceControl
import com.zoffl.mybot.stateful.device.DeviceOwnerPolicies
import com.zoffl.mybot.gateway.device.HiddenApps
import kotlinx.coroutines.CoroutineDispatcher

class DeviceTestOwners(ioDispatcher: CoroutineDispatcher) {
    private val policies = DeviceOwnerPolicies()
    private val connection = AdbConnection(AdbInputLeases(), ioDispatcher)
    val hiddenApps = HiddenApps(connection, policies)
    val deviceControl = AndroidDeviceControl(connection, AndroidAdbSetup(connection, ioDispatcher), hiddenApps, policies, ioDispatcher)
}

fun testDeviceControl(ioDispatcher: CoroutineDispatcher): DeviceControl = DeviceTestOwners(ioDispatcher).deviceControl
