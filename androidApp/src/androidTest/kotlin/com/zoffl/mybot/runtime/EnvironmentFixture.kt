package com.zoffl.mybot.runtime

import android.util.AtomicFile

import kotlinx.coroutines.Dispatchers

import android.app.Application
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import org.koin.core.context.GlobalContext
import com.zoffl.mybot.gateway.settings.ProviderSettings
import java.io.File
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentInstaller
import com.zoffl.mybot.gateway.runtime.AgentProcessLauncher
import com.zoffl.mybot.gateway.runtime.AgentStorage

fun agentEnvironment(app: Application): AgentHostGateway {
    val storage = AgentStorage(app)
    val deviceControl = GlobalContext.get().get<AndroidDeviceControl>()
    return AgentHostGateway(agentProcessLauncher(app), storage, deviceControl, Dispatchers.IO)
}

fun agentProcessLauncher(app: Application): AgentProcessLauncher {
    val storage = AgentStorage(app)
    return AgentProcessLauncher(app, storage, ProviderSettings(AtomicFile(File(File(app.filesDir, "pi/agent"), "auth.json"))), AgentInstaller(app, storage), GlobalContext.get().get(), GlobalContext.get().get(), ioDispatcher = Dispatchers.IO)
}
