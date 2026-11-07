package com.zoffl.mybot.service.device

import android.app.Application
import android.util.Log
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.util.handleFailure

class DeviceRuntime(application: Application, server: DeviceSocketServer, router: DeviceCommandRouter, setup: AndroidAdbSetup) {
    init {
        setup.start(application)
        server.start(application, router).handleFailure { Log.w("DeviceRuntime", it) }
    }
}
