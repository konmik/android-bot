package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext



class AgentRuntimeFactory(
    private val reservations: AgentRuntimeReservations,
    private val deviceControl: AndroidDeviceControl,
) {
    operator fun invoke(child: Process) = AgentRuntime(child, reservations, deviceControl)
}

class AgentRuntimePool(
    private val launcher: AgentProcessLauncher,
    private val createRuntime: AgentRuntimeFactory,
    private val reservations: AgentRuntimeReservations,
    private val ioDispatcher: CoroutineDispatcher,
) {
    suspend fun <T> use(sessionId: String? = null, action: (AgentRuntime) -> Result<T, String>): Result<T, String> = runtimeLock.withLock {
        if (sessionId != null) reservations.awaitAvailable(sessionId).getOrElse { return@withLock Result.Failure(it) }
        val runtime = runtime().getOrElse { return@withLock Result.Failure(it) }
        var succeeded = false
        try {
            action(runtime).also { succeeded = it is Result.Success }
        } finally {
            if (!succeeded) runtime.closeIfUnused()
        }
    }

    suspend fun retain(): Result<AutoCloseable, String> = withContext(ioDispatcher) { use { it.retain() } }

    private suspend fun runtime(): Result<AgentRuntime, String> {
        sharedRuntime?.takeIf { it.isAccepting() }?.let { return Result.Success(it) }
        val process = launcher.launch(null, UUID.randomUUID().toString(), "", null, listOf(
            "/usr/local/bin/node", "--import", "/opt/pi/packages/coding-agent/src/experimental/source-resolver.ts", "/opt/mybot/host.mjs",
        )).getOrElse { return Result.Failure(it) }
        val runtime = createRuntime(process)
        sharedRuntime = runtime
        return Result.Success(runtime)
    }

    private val runtimeLock = Mutex()
    private var sharedRuntime: AgentRuntime? = null

}
