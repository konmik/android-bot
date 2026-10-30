package com.zoffl.mybot

import com.zoffl.mybot.device.AdbConnection
import com.zoffl.mybot.device.AdbInputLeases
import com.zoffl.mybot.device.AdbSetup
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.device.DeviceOwnerPolicies
import com.zoffl.mybot.device.HiddenApps

class DeviceTestOwners {
    private val policies = DeviceOwnerPolicies()
    private val connection = AdbConnection(AdbInputLeases())
    val hiddenApps = HiddenApps(connection, policies)
    val deviceControl = DeviceControl(connection, AdbSetup(connection), hiddenApps, policies)
}

fun testDeviceControl(): DeviceControl = DeviceTestOwners().deviceControl
