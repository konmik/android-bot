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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException

private val STARTUP_TIMEOUT = BuildConfig.PI_STARTUP_TIMEOUT_SECONDS.seconds

private sealed interface PiHostProcessState {
    data object Starting : PiHostProcessState
    data object Ready : PiHostProcessState
    data class Unavailable(val error: String) : PiHostProcessState
}

class PiHostProcess(
    private val app: Application,
    private val installer: PiRuntimeInstaller,
    dispatchers: AppDispatchers,
    private val projectStorage: ProjectStorage,
) {
    private val scope = CoroutineScope(dispatchers.io)
    private val outgoing = Channel<String>()
    private val incoming = Channel<String>(Channel.BUFFERED)
    private val status = MutableStateFlow<PiHostProcessState>(PiHostProcessState.Starting)

    init {
        scope.launch {
            val attempt = launch {
                val error = when (val result = runProcessUntilExit()) {
                    is Result.Failure -> result.error
                    is Result.Success -> "The Pi process stopped."
                }
                closeConnection()
                status.update { current ->
                    if (current is PiHostProcessState.Unavailable) current else PiHostProcessState.Unavailable(error)
                }
            }
            if (withTimeoutOrNull(STARTUP_TIMEOUT) { awaitReady() } == null &&
                failStartup("Pi startup timed out.")
            ) {
                attempt.cancel()
            }
        }
    }

    private fun failStartup(error: String): Boolean {
        val failed = status.compareAndSet(PiHostProcessState.Starting, PiHostProcessState.Unavailable(error))
        if (failed) closeConnection()
        return failed
    }

    private fun closeConnection() {
        outgoing.cancel()
        incoming.close()
    }

    suspend fun awaitReady(): Result<Unit, String> {
        val current = status.first { it != PiHostProcessState.Starting }
        return if (current is PiHostProcessState.Unavailable) Result.Failure(current.error) else Result.Success(Unit)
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

    private suspend fun runProcessUntilExit(): Result<Unit, String> {
        val runtimeRoot = installer.awaitInstalledRoot().getOrElse { return Result.Failure(it) }

        return captureResult({ it.message ?: "Could not start Pi." }) {
            val projectsRoot = Files.createDirectories(projectStorage.hostProjectsDirectory()).toFile()
            val home = Files.createDirectories(app.filesDir.toPath().resolve("linux/data/home")).toFile()
            val directory = Files.createTempDirectory(app.cacheDir.toPath(), "pi-host-").toFile()
            try {
                val errors = File(directory, "stderr")
                val command = piHostInvocation(app, runtimeRoot, directory, projectsRoot, home)
                val builder = ProcessBuilder(command.arguments)
                    .redirectError(errors)
                    .apply { environment().apply { clear(); putAll(command.environment) } }
                val exitCode = streamProcessUntilExit(builder)
                if (exitCode != 0) {
                    return Result.Failure(errors.readText().trim().ifBlank { "Pi exited with code $exitCode." })
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    private suspend fun streamProcessUntilExit(builder: ProcessBuilder): Int = coroutineScope {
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
                        if (status.value == PiHostProcessState.Starting && isReadyMessage(line)) {
                            status.compareAndSet(PiHostProcessState.Starting, PiHostProcessState.Ready)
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

private fun isReadyMessage(line: String): Boolean = try {
    appJson.decodeFromString<PiRpcHeader>(line).type == PiRpcMessageType.Ready
} catch (_: SerializationException) {
    false
}
