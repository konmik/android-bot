package com.zoffl.mybot.service.device

import android.app.Application
import kotlinx.coroutines.CoroutineDispatcher
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.stateful.device.AndroidDeviceControl

class DeviceRuntime(application: Application, backend: DeviceAdbBackend, router: DeviceCommandRouter, control: AndroidDeviceControl, ioDispatcher: CoroutineDispatcher) {
    private val server = DeviceSocketServer(router, ioDispatcher)

    init {
        control.initialize(application, backend)
        control.configure(server)
    }
}
