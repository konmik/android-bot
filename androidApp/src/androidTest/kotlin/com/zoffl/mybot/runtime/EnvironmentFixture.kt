package com.zoffl.mybot.runtime

import kotlinx.coroutines.Dispatchers

import android.app.Application
import com.zoffl.mybot.device.DeviceControl
import org.koin.core.context.GlobalContext
import com.zoffl.mybot.settings.ProviderSettings
import java.io.File

fun agentEnvironment(app: Application): AgentEnvironment {
    val storage = AgentStorage(app.filesDir)
    val reservations = GlobalContext.get().get<AgentRuntimeReservations>()
    val deviceControl = GlobalContext.get().get<DeviceControl>()
    val factory = AgentRuntimeFactory { child -> AgentRuntime(child, reservations, deviceControl) }
    return AgentEnvironment(storage, AgentRuntimePool(agentProcessLauncher(app), factory, reservations, ioDispatcher = Dispatchers.IO), deviceControl, ioDispatcher = Dispatchers.IO)
}

fun agentProcessLauncher(app: Application): AgentProcessLauncher {
    val storage = AgentStorage(app.filesDir)
    return AgentProcessLauncher(app, storage, ProviderSettings(File(app.filesDir, "pi/agent")), AgentInstaller(app, storage), GlobalContext.get().get(), ioDispatcher = Dispatchers.IO)
}
