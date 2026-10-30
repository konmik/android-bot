package com.zoffl.mybot.device

import android.app.Application

class DeviceRuntime(application: Application, backend: DeviceAdbBackend, router: DeviceCommandRouter, control: DeviceControl) {
    private val server = DeviceSocketServer(router)

    init {
        control.initialize(application, backend)
        control.configure(server)
    }
}
