package com.zoffl.mybot.runtime

import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext


internal fun interface AgentRuntimeFactory {
    operator fun invoke(child: Process): AgentRuntime
}

internal class AgentRuntimePool(private val launcher: AgentProcessLauncher, private val createRuntime: AgentRuntimeFactory) {
    suspend fun <T> use(sessionId: String? = null, action: (AgentRuntime) -> T): T = runtimeLock.withLock {
        if (sessionId != null) AgentRuntime.awaitAvailable(sessionId)
        action(runtime())
    }

    suspend fun retain(): AutoCloseable = withContext(Dispatchers.IO) { use { it.retain() } }

    private suspend fun runtime(): AgentRuntime = sharedRuntime?.takeIf { it.isAccepting() }
        ?: createRuntime(launcher.launch(null, UUID.randomUUID().toString(), "", null, listOf(
            "/usr/local/bin/node", "--import", "/opt/pi/packages/coding-agent/src/experimental/source-resolver.ts", "/opt/mybot/host.mjs",
        ))).also { sharedRuntime = it }

    private companion object {
        val runtimeLock = Mutex()
        var sharedRuntime: AgentRuntime? = null
    }
}