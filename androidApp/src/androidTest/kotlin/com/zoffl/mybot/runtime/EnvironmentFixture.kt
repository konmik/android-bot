package com.zoffl.mybot.runtime

import android.app.Application
import com.zoffl.mybot.settings.ProviderSettings
import java.io.File

internal fun agentEnvironment(app: Application) = AgentEnvironment(
    app,
    AgentEnvironment.Storage(app.filesDir),
    ProviderSettings(File(app.filesDir, "pi/agent")),
    ::AgentRuntime,
)
