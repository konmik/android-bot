package com.zoffl.mybot

import com.zoffl.mybot.stateful.device.AdbAuthorizationTimeout

import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.service.device.DeviceSocketServer
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.gateway.device.AdbTransport
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.gateway.device.PreviewSurfaceGateway
import com.zoffl.mybot.stateful.device.AdbPairing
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
