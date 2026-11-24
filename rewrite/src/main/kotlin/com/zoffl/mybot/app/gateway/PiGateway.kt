package com.zoffl.mybot.app.gateway

import android.app.Application
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.appJson
import com.zoffl.mybot.app.util.captureResult
import com.zoffl.mybot.app.util.flatMap
import com.zoffl.mybot.app.util.getOrElse
import java.io.BufferedReader
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement

private val RESPONSE_TIMEOUT = 15.seconds

@Serializable
data class PiSessionState(
    val sessionId: String,
    val sessionName: String? = null,
    val sessionFile: String? = null,
)

@Serializable
private data class PiRpcReply(
    val type: String,
    val id: String? = null,
    val success: Boolean = false,
    val error: String? = null,
    val data: JsonElement? = null,
)

private data class PiConnection(val process: Process, val output: BufferedReader, val errors: File)

sealed interface PiState {
    data object Starting : PiState
    data object Ready : PiState
    data class Unavailable(val error: String) : PiState
}

class PiGateway(
    private val app: Application,
    private val installer: PiRuntimeInstaller,
    dispatchers: AppDispatchers,
) {
    private val io = dispatchers.io
    private val scope = CoroutineScope(io)
    private val connectionLock = Mutex()
    private var connection: PiConnection? = null
    private val mutableState = MutableStateFlow<PiState>(PiState.Starting)
    val state = mutableState.asStateFlow()

    init {
        scope.launch {
            val error = when (val result = runPiUntilExit()) {
                is Result.Failure -> result.error
                is Result.Success -> "The Pi process stopped."
            }
            mutableState.update { PiState.Unavailable(error) }
        }
    }

    suspend fun getSessionState(): Result<PiSessionState, String> {
        val running = state.first { it != PiState.Starting }
        if (running is PiState.Unavailable) return Result.Failure(running.error)

        return connectionLock.withLock {
            val active = connection ?: return Result.Failure("The Pi process stopped.")
            requestSessionState(active)
        }
    }

    private suspend fun runPiUntilExit(): Result<Unit, String> {
        val root = installer.state.mapNotNull { runtime ->
            when (runtime) {
                PiRuntimeState.Installing -> null
                is PiRuntimeState.Failed -> Result.Failure(runtime.error)
                is PiRuntimeState.Ready -> Result.Success(runtime.root)
            }
        }.first().getOrElse { return Result.Failure(it) }

        return captureResult({ it.message ?: "Could not start Pi." }) {
            val directory = Files.createTempDirectory(app.cacheDir.toPath(), "pi-host-").toFile()
            try {
                val errors = File(directory, "stderr")
                val command = piHostInvocation(app, root, directory)
                val process = ProcessBuilder(command.arguments)
                    .redirectError(errors)
                    .apply { environment().apply { clear(); putAll(command.environment) } }
                    .start()
                try {
                    process.inputStream.bufferedReader().use { output ->
                        val active = PiConnection(process, output, errors)
                        awaitStartup(active).getOrElse { return Result.Failure(it) }
                        connectionLock.withLock {
                            connection = active
                            mutableState.update { PiState.Ready }
                        }
                        try {
                            runInterruptible { process.waitFor() }
                        } finally {
                            connectionLock.withLock { connection = null }
                        }
                    }
                } finally {
                    if (process.isAlive) process.destroyForcibly()
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    private suspend fun awaitStartup(active: PiConnection): Result<Unit, String> =
        withResponseTimeout(active) {
            val ready = active.output.readLine()
            if (ready == """{"type":"ready"}""") Result.Success(Unit)
            else Result.Failure(active.errors.readText().trim().ifBlank { "Pi did not become ready." })
        }

    private suspend fun requestSessionState(active: PiConnection): Result<PiSessionState, String> =
        captureResult({ it.message ?: "Could not read the Pi session." }) {
            withResponseTimeout(active) {
                val requestId = UUID.randomUUID().toString()
                val request = """{"id":"$requestId","type":"get_state"}"""
                active.process.outputStream.write("$request\n".toByteArray())
                active.process.outputStream.flush()

                val reply = generateSequence(active.output::readLine)
                    .map { appJson.decodeFromString<PiRpcReply>(it) }
                    .firstOrNull { it.type == "response" && it.id == requestId }
                    ?: return@withResponseTimeout Result.Failure("Pi stopped before returning session state.")
                if (!reply.success) return@withResponseTimeout Result.Failure(reply.error ?: "Could not read the Pi session.")
                val data = reply.data ?: return@withResponseTimeout Result.Failure("Pi did not return session state.")
                val session = appJson.decodeFromJsonElement<PiSessionState>(data)
                if (session.sessionId.isBlank()) return@withResponseTimeout Result.Failure("Pi returned an invalid session ID.")
                Result.Success(session)
            }
        }.flatMap { it }

    private suspend fun <T> withResponseTimeout(active: PiConnection, block: () -> T): T {
        val timeout = scope.launch {
            delay(RESPONSE_TIMEOUT)
            active.process.destroyForcibly()
        }
        try {
            return runInterruptible(io, block)
        } finally {
            timeout.cancel()
        }
    }
}
