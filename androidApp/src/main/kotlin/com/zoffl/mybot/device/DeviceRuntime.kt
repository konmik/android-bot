package com.zoffl.mybot.device

import android.app.Application
import kotlinx.coroutines.CoroutineDispatcher

class DeviceRuntime(application: Application, backend: DeviceAdbBackend, router: DeviceCommandRouter, control: DeviceControl, ioDispatcher: CoroutineDispatcher) {
    private val server = DeviceSocketServer(router, ioDispatcher)

    init {
        control.initialize(application, backend)
        control.configure(server)
    }
}
