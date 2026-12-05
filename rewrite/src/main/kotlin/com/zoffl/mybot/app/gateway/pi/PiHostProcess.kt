package com.zoffl.mybot.app.gateway.pi

import android.app.Application
import android.content.pm.ApplicationInfo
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
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

private const val HOST_OUTPUT_BUFFER_CAPACITY = 256
private const val HOST_STOPPED_ERROR = "The Pi process stopped."
private const val HOST_WRITE_ERROR = "Could not write to Pi."
private const val HOST_CLOSED_OUTPUT_ERROR = "Pi closed its output."

@Serializable
private data class PiReadyHeader(val type: String)

private sealed interface PiHostProcessState {
    data object Starting : PiHostProcessState
    data object Ready : PiHostProcessState
    data class Unavailable(val error: String) : PiHostProcessState
}

private class PiHostRun(dispatchers: AppDispatchers) {
    val scope = CoroutineScope(Job() + dispatchers.io)
    val incoming = Channel<String>(HOST_OUTPUT_BUFFER_CAPACITY)
    val status = MutableStateFlow<PiHostProcessState>(PiHostProcessState.Starting)
    val writeMutex = Mutex()
    @Volatile var stdin: OutputStream? = null
    @Volatile var process: Process? = null
    @Volatile var job: Job? = null

    fun closedOutputError(): String =
        (status.value as? PiHostProcessState.Unavailable)?.error ?: HOST_CLOSED_OUTPUT_ERROR

    fun finish(error: String) {
        status.update { it as? PiHostProcessState.Unavailable ?: PiHostProcessState.Unavailable(error) }
        stdin = null
        incoming.close()
    }

    fun requestStop() {
        finish(HOST_STOPPED_ERROR)
        destroyProcess(process, wait = false)
        scope.cancel()
    }
}

class PiHostProcess(
    private val app: Application,
    private val installer: PiRuntimeInstaller,
    private val dispatchers: AppDispatchers,
) {
    private val lifecycleMutex = Mutex()
    private val activeRun = AtomicReference<PiHostRun?>(null)

    fun start() {
        val run = PiHostRun(dispatchers)
        activeRun.getAndSet(run)?.requestStop()
        run.job = run.scope.launch {
            lifecycleMutex.withLock {
                val error = when (val result = runProcessUntilExit(run)) {
                    is Result.Failure -> result.error
                    is Result.Success -> HOST_STOPPED_ERROR
                }
                run.finish(error)
            }
        }
    }

    suspend fun awaitReady(): Result<Unit, String> {
        val run = activeRun.get() ?: return Result.Failure(HOST_STOPPED_ERROR)
        val current = run.status.first { it != PiHostProcessState.Starting }
        return if (current is PiHostProcessState.Unavailable) Result.Failure(current.error) else Result.Success(Unit)
    }

    suspend fun writeLine(line: String): Result<Unit, String> {
        val run = activeRun.get() ?: return Result.Failure(HOST_WRITE_ERROR)
        return withContext(dispatchers.io) {
            run.writeMutex.withLock {
                val output = run.stdin ?: return@withLock Result.Failure(HOST_WRITE_ERROR)
                captureResult(HOST_WRITE_ERROR) {
                    runInterruptible {
                        output.write("$line\n".toByteArray())
                        output.flush()
                    }
                }
            }
        }
    }

    suspend fun readLine(): Result<String, String> {
        val run = activeRun.get() ?: return Result.Failure(HOST_CLOSED_OUTPUT_ERROR)
        val line = run.incoming.receiveCatching().getOrNull()
        return if (line != null) Result.Success(line) else Result.Failure(run.closedOutputError())
    }

    fun requestStop() {
        activeRun.getAndSet(null)?.requestStop()
    }

    private suspend fun runProcessUntilExit(run: PiHostRun): Result<Unit, String> {
        val runtimeRoot = installer.ensureInstalledRoot().getOrElse { return Result.Failure(it) }
        val directory = captureResult({ it.message ?: "Could not start Pi." }) {
            Files.createTempDirectory(app.cacheDir.toPath(), "pi-host-").toFile()
        }.getOrElse { return Result.Failure(it) }
        return try {
            launchAndMonitorProcess(run, runtimeRoot, directory)
        } finally {
            withContext(NonCancellable) { captureResult("") { directory.deleteRecursively() } }
        }
    }

    private suspend fun launchAndMonitorProcess(run: PiHostRun, runtimeRoot: File, directory: File): Result<Unit, String> {
        val errors = File(directory, "stderr")
        val process = startOsProcess(runtimeRoot, directory, errors).getOrElse { return Result.Failure(it) }
        run.process = process
        return try {
            run.writeMutex.withLock { run.stdin = process.outputStream }
            exitResult(streamProcessUntilExit(process, run), errors)
        } finally {
            withContext(NonCancellable) {
                run.writeMutex.withLock { run.stdin = null }
                destroyProcess(process, wait = true)
                run.process = null
            }
        }
    }

    private suspend fun startOsProcess(runtimeRoot: File, directory: File, errors: File): Result<Process, String> =
        captureResult({ it.message ?: "Could not start Pi." }) {
            val projectsRoot = app.filesDir.toPath().resolve(PROJECTS_RELATIVE_PATH).toFile()
            val home = app.filesDir.toPath().resolve(LINUX_HOME_RELATIVE_PATH).toFile()
            val command = piHostInvocation(app, runtimeRoot, directory, projectsRoot, home)
            runInterruptible(dispatchers.io) {
                ProcessBuilder(command.arguments)
                    .redirectError(errors)
                    .apply { environment().apply { clear(); putAll(command.environment) } }
                    .start()
            }
        }

    private suspend fun streamProcessUntilExit(process: Process, run: PiHostRun): Int = coroutineScope {
        val reader = launch { readStdoutUntilEof(process, run) }
        try {
            val exitCode = runInterruptible { process.waitFor() }
            reader.join()
            exitCode
        } finally {
            destroyProcess(process, wait = false)
            reader.cancel()
        }
    }

    private suspend fun readStdoutUntilEof(process: Process, run: PiHostRun) {
        captureResult(HOST_CLOSED_OUTPUT_ERROR) {
            process.inputStream.bufferedReader().use { stdout ->
                while (true) {
                    val line = runInterruptible { stdout.readLine() } ?: break
                    handleStdoutLine(line, run)
                }
            }
        }
        handlePrematureEof(process, run)
    }

    private fun handlePrematureEof(process: Process, run: PiHostRun) {
        if (!process.isAlive) return
        val previous = run.status.getAndUpdate { current ->
            if (current == PiHostProcessState.Starting) {
                PiHostProcessState.Unavailable("Pi closed its output before it was ready.")
            } else {
                current
            }
        }
        if (previous == PiHostProcessState.Starting) destroyProcess(process, wait = false)
    }

    private suspend fun handleStdoutLine(line: String, run: PiHostRun) {
        if (isReadyMessage(line)) {
            val previous = run.status.getAndUpdate { if (it == PiHostProcessState.Starting) PiHostProcessState.Ready else it }
            if (previous == PiHostProcessState.Starting) return
        }
        run.incoming.send(line)
    }

    private fun exitResult(exitCode: Int, errors: File): Result<Unit, String> {
        if (exitCode == 0) return Result.Success(Unit)
        val detail = captureResult("") { errors.readText().trim() }.getOrElse { "" }
        return Result.Failure(detail.ifBlank { "Pi exited with code $exitCode." })
    }
}

private fun destroyProcess(process: Process?, wait: Boolean) {
    if (process == null) return
    captureResult("") {
        if (process.isAlive) {
            val destroyed = process.destroyForcibly()
            if (wait) destroyed.waitFor()
        }
    }
    if (wait) {
        captureResult("") { process.outputStream.close() }
        captureResult("") { process.inputStream.close() }
    }
}

private fun isReadyMessage(line: String): Boolean =
    captureResult("") { appJson.decodeFromString<PiReadyHeader>(line).type == "ready" }.getOrElse { false }

data class ProotInvocation(val arguments: List<String>, val environment: Map<String, String>)

@Serializable
private data class DebugDeepSeekCredential(val apiKey: String)

fun piHostInvocation(
    app: Application,
    runtimeRoot: File,
    temporaryDirectory: File,
    projectsDirectory: File,
    homeDirectory: File,
): ProotInvocation {
    val native = app.applicationInfo.nativeLibraryDir
    val environment = prootEnvironment(app, native, temporaryDirectory)
    val arguments = prootArguments(native, runtimeRoot, temporaryDirectory, projectsDirectory, homeDirectory, environment)
    return ProotInvocation(arguments, environment)
}

private fun prootEnvironment(app: Application, native: String, temporaryDirectory: File): Map<String, String> = buildMap {
    put("LD_LIBRARY_PATH", native)
    put("PROOT_LOADER", "$native/libproot_loader.so")
    put("PROOT_TMP_DIR", temporaryDirectory.absolutePath)
    put("HOME", "/root")
    put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
    put("TMPDIR", "/tmp")
    put("SHELL", "/bin/bash")
    put("LANG", "C.UTF-8")
    if (File(native, "libproot_loader32.so").isFile) put("PROOT_LOADER_32", "$native/libproot_loader32.so")
    if ((app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
        val credential = app.assets.open("runtime/model.json").bufferedReader().use {
            appJson.decodeFromString<DebugDeepSeekCredential>(it.readText())
        }
        put("DEEPSEEK_API_KEY", credential.apiKey)
    }
}

private fun prootArguments(
    native: String,
    runtimeRoot: File,
    temporaryDirectory: File,
    projectsDirectory: File,
    homeDirectory: File,
    environment: Map<String, String>,
): List<String> {
    val mounts = listOf(
        "/dev", "/proc", "/sys",
        "${temporaryDirectory.absolutePath}:/tmp",
        "${projectsDirectory.absolutePath}:$PROOT_PROJECTS_PATH",
        "${homeDirectory.absolutePath}:/root",
    )
    val unsetKeys = environment.keys.filter { it.startsWith("PROOT_") || it == "LD_LIBRARY_PATH" }
    return buildList {
        addAll(listOf("$native/libproot_exec.so", "--kill-on-exit", "--link2symlink", "-0", "-r", runtimeRoot.absolutePath))
        mounts.forEach { addAll(listOf("-b", it)) }
        addAll(listOf("-w", PROOT_PROJECTS_PATH, "/usr/bin/env"))
        unsetKeys.forEach { addAll(listOf("-u", it)) }
        addAll(listOf("/usr/local/bin/node", "/opt/mybot/pi-host.mjs"))
    }
}
