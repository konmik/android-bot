package com.zoffl.mybot.device

import android.app.Application

internal class DeviceRuntime(application: Application, backend: DeviceAdbBackend, router: DeviceCommandRouter) {
    private val server = DeviceSocketServer(router)

    init {
        DeviceControl.initialize(application, backend)
        server.start(application)
    }
}
