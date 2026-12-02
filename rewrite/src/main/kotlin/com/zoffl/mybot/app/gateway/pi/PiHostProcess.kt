package com.zoffl.mybot.app.gateway.pi

import android.app.Application
import android.content.pm.ApplicationInfo
import com.zoffl.mybot.app.BuildConfig
import com.zoffl.mybot.app.gateway.LINUX_HOME_RELATIVE_PATH
import com.zoffl.mybot.app.gateway.PROJECTS_RELATIVE_PATH
import com.zoffl.mybot.app.gateway.PROOT_PROJECTS_PATH
import com.zoffl.mybot.app.gateway.PiRuntimeInstaller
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

private val STARTUP_TIMEOUT = BuildConfig.PI_STARTUP_TIMEOUT_SECONDS.seconds

@Serializable
private data class PiReadyHeader(val type: String)

private sealed interface PiHostProcessState {
    data object Starting : PiHostProcessState
    data object Ready : PiHostProcessState
    data class Unavailable(val error: String) : PiHostProcessState
}

class PiHostProcess(
    private val app: Application,
    private val installer: PiRuntimeInstaller,
    dispatchers: AppDispatchers,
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
                    current as? PiHostProcessState.Unavailable ?: PiHostProcessState.Unavailable(error)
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
            val projectsRoot = app.filesDir.toPath().resolve(PROJECTS_RELATIVE_PATH).toFile()
            val home = app.filesDir.toPath().resolve(LINUX_HOME_RELATIVE_PATH).toFile()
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
    appJson.decodeFromString<PiReadyHeader>(line).type == "ready"
} catch (_: SerializationException) {
    false
}

private data class ProotInvocation(val arguments: List<String>, val environment: Map<String, String>)

@Serializable
private data class DebugDeepSeekCredential(val apiKey: String)

private fun piHostInvocation(
    app: Application,
    runtimeRoot: File,
    temporaryDirectory: File,
    projectsDirectory: File,
    homeDirectory: File,
): ProotInvocation {
    val native = app.applicationInfo.nativeLibraryDir
    val environment = mutableMapOf(
        "LD_LIBRARY_PATH" to native,
        "PROOT_LOADER" to "$native/libproot_loader.so",
        "PROOT_TMP_DIR" to temporaryDirectory.absolutePath,
        "HOME" to "/root",
        "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        "TMPDIR" to "/tmp",
        "SHELL" to "/bin/bash",
        "LANG" to "C.UTF-8",
    )
    if (File(native, "libproot_loader32.so").isFile) {
        environment["PROOT_LOADER_32"] = "$native/libproot_loader32.so"
    }
    if ((app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
        val credential = app.assets.open("runtime/model.json").bufferedReader().use {
            appJson.decodeFromString<DebugDeepSeekCredential>(it.readText())
        }
        environment["DEEPSEEK_API_KEY"] = credential.apiKey
    }
    val arguments = buildList {
        addAll(listOf("$native/libproot_exec.so", "--kill-on-exit", "--link2symlink", "-0", "-r", runtimeRoot.absolutePath))
        val mounts = listOf(
            "/dev",
            "/proc",
            "/sys",
            "${temporaryDirectory.absolutePath}:/tmp",
            "${projectsDirectory.absolutePath}:$PROOT_PROJECTS_PATH",
            "${homeDirectory.absolutePath}:/root",
        )
        for (mount in mounts) {
            addAll(listOf("-b", mount))
        }
        addAll(listOf("-w", PROOT_PROJECTS_PATH, "/usr/bin/env"))
        for (key in environment.keys.filter { it.startsWith("PROOT_") || it == "LD_LIBRARY_PATH" }) {
            addAll(listOf("-u", key))
        }
        addAll(listOf("/usr/local/bin/node", "/opt/mybot/pi-host.mjs"))
    }
    return ProotInvocation(arguments, environment)
}
