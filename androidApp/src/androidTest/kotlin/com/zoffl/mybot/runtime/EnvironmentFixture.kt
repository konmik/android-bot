package com.zoffl.mybot.runtime

import android.util.AtomicFile

import android.content.Context

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers

import android.app.Application
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import org.koin.core.context.GlobalContext
import com.zoffl.mybot.gateway.settings.ProviderSettings
import java.io.File
import com.zoffl.mybot.gateway.runtime.AgentEnvironment
import com.zoffl.mybot.gateway.runtime.AgentInstaller
import com.zoffl.mybot.gateway.runtime.AgentProcessLauncher
import com.zoffl.mybot.gateway.runtime.AgentRuntime
import com.zoffl.mybot.gateway.runtime.AgentRuntimeFactory
import com.zoffl.mybot.gateway.runtime.AgentRuntimePool
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import com.zoffl.mybot.gateway.runtime.AgentStorage

fun agentEnvironment(app: Application): AgentEnvironment {
    val storage = AgentStorage(app)
    val reservations = GlobalContext.get().get<AgentRuntimeReservations>()
    val deviceControl = GlobalContext.get().get<AndroidDeviceControl>()
    val factory = mockk<AgentRuntimeFactory> { every { this@mockk.invoke(any()) } answers { val child: Process = arg(0); AgentRuntime(child, reservations, deviceControl)  } }
    return AgentEnvironment(storage, AgentRuntimePool(agentProcessLauncher(app), factory, reservations, ioDispatcher = Dispatchers.IO), deviceControl, ioDispatcher = Dispatchers.IO)
}

fun agentProcessLauncher(app: Application): AgentProcessLauncher {
    val storage = AgentStorage(app)
    return AgentProcessLauncher(app, storage, ProviderSettings(AtomicFile(File(File(app.filesDir, "pi/agent"), "auth.json"))), AgentInstaller(app, storage), GlobalContext.get().get(), GlobalContext.get().get(), ioDispatcher = Dispatchers.IO)
}
