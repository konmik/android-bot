package com.zoffl.mybot

import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbSetup
import com.zoffl.mybot.stateful.device.DeviceControl
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.stateful.device.AdbPairingState
import org.koin.core.context.GlobalContext

fun testDeviceControl(): DeviceControl = GlobalContext.get().get()
fun testAdbConnection(): AdbConnection = GlobalContext.get().get()
fun testAdbSetup(): AdbSetup = GlobalContext.get().get()
fun testHiddenApps(): HiddenApps = GlobalContext.get().get()
fun testAdbPairingState(): AdbPairingState = GlobalContext.get().get()
