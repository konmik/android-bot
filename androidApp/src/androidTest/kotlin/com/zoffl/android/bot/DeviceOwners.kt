package com.zoffl.android.bot

import com.zoffl.android.bot.stateful.device.AdbAuthorizationTimeout

import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.DeviceSocketServer
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.gateway.device.PreviewSurfaceGateway
import com.zoffl.android.bot.stateful.device.AdbPairing
import org.koin.core.context.GlobalContext

fun testDeviceControl(): AndroidDeviceControl = GlobalContext.get().get()
fun testAdbConnection(): AdbConnection = GlobalContext.get().get()
fun testAdbTransport(): AdbTransport = GlobalContext.get().get()
fun testAdbSetup(): AndroidAdbSetup = GlobalContext.get().get()
fun testHiddenApps(): HiddenApps = GlobalContext.get().get()
fun testAdbPairing(): AdbPairing = GlobalContext.get().get()

fun testAdbAuthorizationTimeout(): AdbAuthorizationTimeout = GlobalContext.get().get()

fun testDeviceSocketServer(): DeviceSocketServer = GlobalContext.get().get()
fun testPreviewSurface(): PreviewSurfaceGateway = GlobalContext.get().get()
