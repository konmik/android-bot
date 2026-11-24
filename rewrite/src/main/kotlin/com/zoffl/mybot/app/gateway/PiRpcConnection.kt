package com.zoffl.mybot.app.gateway

import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.appJson
import com.zoffl.mybot.app.util.captureResult
import com.zoffl.mybot.app.util.getOrElse
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.serializer

private val RESPONSE_TIMEOUT = 15.seconds

@Serializable
private data class PiRpcCommand(val id: String, val type: String, val cwd: String)

@Serializable
private data class PiRpcReply(
    val type: String,
    val id: String? = null,
    val success: Boolean = false,
    val error: String? = null,
)

@Serializable
private data class PiRpcPayload<R>(val data: R)

class PiRpcConnection(private val host: PiHost) {
    private val requestLock = Mutex()

    suspend inline fun <reified R> request(method: String, cwd: String): Result<R, String> =
        request(method, cwd, serializer<R>())

    suspend fun <R> request(
        method: String,
        cwd: String,
        responseSerializer: KSerializer<R>,
    ): Result<R, String> = requestLock.withLock {
        val running = host.state.first { it != PiHostState.Starting }
        if (running is PiHostState.Unavailable) return Result.Failure(running.error)

        val line = exchange(method, cwd).getOrElse { return Result.Failure(it) }
        captureResult({ it.message ?: "Could not decode the Pi RPC reply." }) {
            appJson.decodeFromString(PiRpcPayload.serializer(responseSerializer), line).data
        }
    }

    private fun decodeReply(line: String): PiRpcReply? = try {
        appJson.decodeFromString<PiRpcReply>(line)
    } catch (_: SerializationException) {
        null
    }

    private suspend fun exchange(method: String, cwd: String): Result<String, String> {
        val requestId = UUID.randomUUID().toString()
        val request = appJson.encodeToString(PiRpcCommand(requestId, method, cwd))
        return withTimeoutOrNull(RESPONSE_TIMEOUT) { sendAndReadReply(requestId, request) }
            ?: Result.Failure("Pi did not reply in time.")
    }

    private suspend fun sendAndReadReply(requestId: String, request: String): Result<String, String> {
        host.writeLine(request).getOrElse { return Result.Failure(it) }
        while (true) {
            currentCoroutineContext().ensureActive()
            val line = host.readLine().getOrElse { return Result.Failure(it) }
            val reply = decodeReply(line) ?: continue
            if (reply.type != "response" || reply.id != requestId) continue
            if (!reply.success) return Result.Failure(reply.error ?: "Pi RPC request failed.")
            return Result.Success(line)
        }
    }
}
