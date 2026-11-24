package com.zoffl.mybot.app.gateway

import android.app.Application
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.appJson
import com.zoffl.mybot.app.util.captureResult
import com.zoffl.mybot.app.util.getOrElse
import java.io.BufferedReader
import java.io.File
import java.io.Writer
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.Serializable

private val STARTUP_TIMEOUT = 15.seconds
private const val STARTUP_REQUEST_ID = "startup"

@Serializable
private data class PiReady(val version: String)

@Serializable
private data class PiRpcReply(
    val type: String,
    val id: String? = null,
    val success: Boolean = false,
    val error: String? = null,
)

sealed interface PiState {
    data object Starting : PiState
    data class Ready(val version: String) : PiState
    data class Unavailable(val error: String) : PiState
}

class PiGateway(
    private val app: Application,
    private val installer: PiRuntimeInstaller,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(dispatchers.io)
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

    suspend fun readVersion(): Result<String, String> = state.mapNotNull { pi ->
        when (pi) {
            PiState.Starting -> null
            is PiState.Ready -> Result.Success(pi.version)
            is PiState.Unavailable -> Result.Failure(pi.error)
        }
    }.first()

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
                        val ready = awaitStartup(process, output, errors).getOrElse { return Result.Failure(it) }
                        mutableState.update { PiState.Ready(ready.version) }
                        output.copyTo(Writer.nullWriter())
                    }
                } finally {
                    if (process.isAlive) process.destroyForcibly()
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    private suspend fun awaitStartup(
        process: Process,
        output: BufferedReader,
        errors: File,
    ): Result<PiReady, String> = coroutineScope {
        val timeout = launch {
            delay(STARTUP_TIMEOUT)
            process.destroyForcibly()
        }
        try {
            runInterruptible {
                val request = """{"id":"$STARTUP_REQUEST_ID","type":"get_state"}"""
                process.outputStream.write("$request\n".toByteArray())
                process.outputStream.flush()

                val line = output.readLine()
                    ?: return@runInterruptible Result.Failure(errors.readText().trim().ifBlank { "Pi did not become ready." })
                val ready = appJson.decodeFromString<PiReady>(line)
                if (ready.version.isBlank()) return@runInterruptible Result.Failure("Pi returned an invalid version.")

                val reply = generateSequence(output::readLine)
                    .map { appJson.decodeFromString<PiRpcReply>(it) }
                    .firstOrNull { it.type == "response" && it.id == STARTUP_REQUEST_ID }
                if (reply?.success == true) Result.Success(ready)
                else Result.Failure(reply?.error ?: "Pi did not confirm it was ready.")
            }
        } finally {
            timeout.cancel()
        }
    }
}
