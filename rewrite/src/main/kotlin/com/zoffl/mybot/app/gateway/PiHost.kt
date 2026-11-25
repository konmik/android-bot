package com.zoffl.mybot.app.gateway

import android.app.Application
import com.zoffl.mybot.app.BuildConfig
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.appJson
import com.zoffl.mybot.app.util.captureResult
import com.zoffl.mybot.app.util.getOrElse
import java.io.File
import java.nio.file.Files
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException

private val STARTUP_TIMEOUT = BuildConfig.PI_STARTUP_TIMEOUT_SECONDS.seconds

sealed interface PiHostState {
    data object Starting : PiHostState
    data object Running : PiHostState
    data class Unavailable(val error: String) : PiHostState
}

class PiHost(
    private val app: Application,
    private val installer: PiRuntimeInstaller,
    dispatchers: AppDispatchers,
    private val projects: ProjectStorage,
) {
    private val scope = CoroutineScope(dispatchers.io)
    private val outgoing = Channel<String>()
    private val incoming = Channel<String>(Channel.BUFFERED)
    private val mutableState = MutableStateFlow<PiHostState>(PiHostState.Starting)
    val state = mutableState.asStateFlow()

    init {
        scope.launch {
            val attempt = launch {
                val error = when (val result = runPiUntilExit()) {
                    is Result.Failure -> result.error
                    is Result.Success -> "The Pi process stopped."
                }
                closeConnection()
                mutableState.update { current ->
                    if (current is PiHostState.Unavailable) current else PiHostState.Unavailable(error)
                }
            }
            if (withTimeoutOrNull(STARTUP_TIMEOUT) { awaitRunning() } == null &&
                failStartup("Pi startup timed out.")
            ) {
                attempt.cancel()
            }
        }
    }

    private fun failStartup(error: String): Boolean {
        val failed = mutableState.compareAndSet(PiHostState.Starting, PiHostState.Unavailable(error))
        if (failed) closeConnection()
        return failed
    }

    private fun closeConnection() {
        outgoing.cancel()
        incoming.close()
    }

    suspend fun awaitRunning(): Result<Unit, String> {
        val current = state.first { it != PiHostState.Starting }
        return if (current is PiHostState.Unavailable) Result.Failure(current.error) else Result.Success(Unit)
    }

    suspend fun writeLine(line: String): Result<Unit, String> = try {
        captureResult("Could not write to Pi.") { outgoing.send(line) }
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
        Result.Failure("Could not write to Pi.")
    }

    suspend fun readLine(): Result<String, String> {
        val line = incoming.receiveCatching().getOrNull()
        return if (line == null) Result.Failure("Pi closed its output.") else Result.Success(line)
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
            val projectsRoot = Files.createDirectories(projects.projectsDirectory()).toFile()
            val home = Files.createDirectories(app.filesDir.toPath().resolve("linux/data/home")).toFile()
            val directory = Files.createTempDirectory(app.cacheDir.toPath(), "pi-host-").toFile()
            try {
                val errors = File(directory, "stderr")
                val command = piHostInvocation(app, root, directory, projectsRoot, home)
                val builder = ProcessBuilder(command.arguments)
                    .redirectError(errors)
                    .apply { environment().apply { clear(); putAll(command.environment) } }
                val exitCode = exchangeLinesUntilExit(builder)
                if (exitCode != 0) {
                    return Result.Failure(errors.readText().trim().ifBlank { "Pi exited with code $exitCode." })
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    private suspend fun exchangeLinesUntilExit(builder: ProcessBuilder): Int = coroutineScope {
        currentCoroutineContext().ensureActive()
        val process = builder.start()
        val writer = launch {
            process.outputStream.use { stdin ->
                for (line in outgoing) {
                    runInterruptible {
                        stdin.write("$line\n".toByteArray())
                        stdin.flush()
                    }
                }
            }
        }
        val reader = launch {
            try {
                process.inputStream.bufferedReader().use { stdout ->
                    while (true) {
                        val line = runInterruptible { stdout.readLine() } ?: break
                        if (state.value == PiHostState.Starting && isReady(line)) {
                            mutableState.compareAndSet(PiHostState.Starting, PiHostState.Running)
                        } else {
                            incoming.send(line)
                        }
                    }
                }
                if (process.isAlive && failStartup("Pi closed its output before it was ready.")) {
                    this@coroutineScope.cancel()
                }
            } finally {
                incoming.close()
            }
        }
        try {
            runInterruptible { process.waitFor() }
        } finally {
            try {
                if (process.isAlive) process.destroyForcibly()
            } finally {
                writer.cancel()
                reader.cancel()
            }
        }
    }
}

private fun isReady(line: String): Boolean = try {
    appJson.decodeFromString<PiRpcHeader>(line).type == PiRpcMessageType.Ready
} catch (_: SerializationException) {
    false
}
