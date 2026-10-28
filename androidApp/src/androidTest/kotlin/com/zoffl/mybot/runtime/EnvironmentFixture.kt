package com.zoffl.mybot.runtime

import android.app.Application
import com.zoffl.mybot.settings.ProviderSettings
import java.io.File

internal fun agentEnvironment(app: Application): AgentEnvironment {
    val storage = AgentStorage(app.filesDir)
    return AgentEnvironment(storage, AgentRuntimePool(agentProcessLauncher(app), ::AgentRuntime))
}

internal fun agentProcessLauncher(app: Application): AgentProcessLauncher {
    val storage = AgentStorage(app.filesDir)
    return AgentProcessLauncher(app, storage, ProviderSettings(File(app.filesDir, "pi/agent")), AgentInstaller(app, storage))
}
