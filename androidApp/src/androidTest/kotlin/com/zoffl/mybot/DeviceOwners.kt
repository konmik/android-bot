package com.zoffl.mybot

import com.zoffl.mybot.device.AdbConnection
import com.zoffl.mybot.device.AdbSetup
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.device.HiddenApps
import com.zoffl.mybot.ui.adb.AdbPairingState
import org.koin.core.context.GlobalContext

fun testDeviceControl(): DeviceControl = GlobalContext.get().get()
fun testAdbConnection(): AdbConnection = GlobalContext.get().get()
fun testAdbSetup(): AdbSetup = GlobalContext.get().get()
fun testHiddenApps(): HiddenApps = GlobalContext.get().get()
fun testAdbPairingState(): AdbPairingState = GlobalContext.get().get()
