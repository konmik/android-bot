package com.zoffl.mybot.gateway.settings

import java.io.BufferedWriter
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.gateway.runtime.AgentConnection
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject

private data class ProviderConnectionState(val open: Boolean = true, val queuedFrames: List<JsonObject> = emptyList())

class ProviderConnection(private val transport: AgentConnection) : AutoCloseable {
    private val writer = BufferedWriter(transport.output.writer())
    private val writes = Any()
    private val mutableState = MutableStateFlow(ProviderConnectionState())

    fun enqueue(command: JsonObject): Result<Unit, String> {
        val previous = mutableState.getAndUpdate { current ->
            if (current.open) current.copy(queuedFrames = current.queuedFrames + command) else current
        }
        return if (previous.open) Result.Success(Unit) else Result.Failure("Provider settings are not running.")
    }

    fun write(command: JsonObject? = null, requestJob: Job? = null): Result<Unit, String> = synchronized(writes) {
        requestJob?.ensureActive()
        val previous = mutableState.getAndUpdate { current ->
            if (current.open) current.copy(queuedFrames = emptyList()) else current
        }
        if (!previous.open) return Result.Failure("Provider settings are not running.")
        captureResult({ it.message ?: "Provider settings stopped." }) {
            for (queued in previous.queuedFrames) {
                writer.write(queued.toString())
                writer.newLine()
            }
            requestJob?.ensureActive()
            if (command != null) {
                writer.write(command.toString())
                writer.newLine()
            }
            writer.flush()
        }
    }

    override fun close() {
        mutableState.update { it.copy(open = false, queuedFrames = emptyList()) }
        transport.close()
    }
}
