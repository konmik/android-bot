package com.zoffl.android.bot.gateway.runtime

import com.zoffl.android.bot.util.AppDispatchers
import android.app.Application
import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import java.io.File
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

const val HOST_MOUNT_DIRECTORY = "host"

class LinuxProcesses(
    private val app: Application,
    private val storage: AgentStorage,
    private val installer: AgentInstaller,
    private val groups: AndroidProcessGroups,
    private val dispatchers: AppDispatchers,
) : LinuxProcessIO by groups {
    @Serializable
    private data class ModelConfiguration(val apiKey: String? = null)

    private data class Invocation(val arguments: List<String>, val environment: Map<String, String>)

    private sealed class Program(val cwd: String, val command: List<String>) {
        data object Host : Program("/workspace", listOf("/usr/local/bin/node", "/opt/com.zoffl.android.bot/host.mjs"))
        class Shell(cwd: String, command: String, val owner: String, val displayPolicy: DisplayPolicy) :
            Program(cwd, listOf("/bin/bash", "-c", "cd -- \"\$1\" && exec /bin/bash -lc \"\$2\"", "scheduled", cwd, command))
    }

    suspend fun openHost(): Result<LinuxProcessId, String> = open(Program.Host)

    suspend fun runShell(
        cwd: String, command: String, owner: String, displayPolicy: DisplayPolicy, outputLimit: Int = 65_536,
    ): Result<CommandOutput, String> {
        val process = open(Program.Shell(cwd, command, owner, displayPolicy)).getOrElse { return Result.Failure(it) }
        return try {
            groups.start(process, closeInput = true).handleFailure { return Result.Failure(it) }
            groups.collect(process, outputLimit)
        } finally {
            withContext(NonCancellable) { groups.release(process) }
        }
    }

    private suspend fun open(program: Program): Result<LinuxProcessId, String> {
        val invocation = withContext(dispatchers.io) {
            buildInvocation(program)
        }.getOrElse { return Result.Failure(it) }
        return groups.open(invocation.arguments, invocation.environment, startImmediately = program == Program.Host)
    }

    private suspend fun buildInvocation(program: Program): Result<Invocation, String> =
        captureResult(::prepareEnvironmentError) { prepareInvocation(program) }.getOrElse { Result.Failure(it) }

    private fun prepareEnvironmentError(error: Exception): String =
        error.message ?: "Could not prepare the Linux environment."

    private suspend fun prepareInvocation(program: Program): Result<Invocation, String> {
        val rootResult = installer.prepare()
        if (rootResult is Result.Failure) return rootResult
        val native = app.applicationInfo.nativeLibraryDir
        val environment = baseEnvironment(native)
        val args = baseProotArgs(native, (rootResult as Result.Success).value)
        val deviceAdded = appendDeviceControl(args, environment)
        if (deviceAdded is Result.Failure) return deviceAdded
        val programAdded = appendProgramConfig(program, args, environment)
        if (programAdded is Result.Failure) return programAdded
        appendEnvCommand(program, args, environment)
        return Result.Success(Invocation(args + program.command, environment))
    }

    private fun baseEnvironment(native: String): MutableMap<String, String> {
        val environment = mutableMapOf(
            "LD_LIBRARY_PATH" to native,
            "PROOT_LOADER" to "$native/libproot_loader.so",
            "PROOT_TMP_DIR" to app.cacheDir.absolutePath,
            "HOME" to "/root",
            "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "TMPDIR" to "/tmp",
            "SHELL" to "/bin/bash",
            "LANG" to "C.UTF-8",
            "APP_NAME" to BuildConfig.APP_NAME,
        )
        if (File(native, "libproot_loader32.so").isFile) environment["PROOT_LOADER_32"] = "$native/libproot_loader32.so"
        return environment
    }

    private fun baseProotArgs(native: String, root: File): MutableList<String> = mutableListOf(
        "$native/libproot_exec.so", "--kill-on-exit", "--link2symlink", "-0", "-r", root.absolutePath,
        "-b", "/dev", "-b", "/proc", "-b", "/sys",
        "-b", "/:/$HOST_MOUNT_DIRECTORY",
        "-b", "${storage.workspaceDirectory()}:/workspace",
        "-b", "${storage.projectsDirectory()}:/projects",
        "-b", "${storage.homeDirectory()}:/root",
        "-b", "${storage.temporaryDirectory()}:/tmp",
        "-b", "${storage.sessionsDirectory()}:/sessions",
    )

    private fun appendDeviceControl(args: MutableList<String>, environment: MutableMap<String, String>): Result<Unit, String> {
        val bridge = storage.deviceControlDirectory()
        val socketFile = storage.deviceControlSocketFile()
        if (!isDeviceControlReady(bridge, socketFile)) return Result.Failure("Device control has not started.")
        args += listOf("-b", "${bridge.absolutePath}:/device-control")
        environment["PHONE_SOCKET"] = "/device-control/control.sock"
        return Result.Success(Unit)
    }

    private fun isDeviceControlReady(bridge: File, socketFile: File): Boolean =
        bridge.isDirectory && socketFile.exists() && !socketFile.isDirectory

    private fun appendProgramConfig(
        program: Program,
        args: MutableList<String>,
        environment: MutableMap<String, String>,
    ): Result<Unit, String> {
        if (program is Program.Shell) {
            environment["PHONE_OWNER"] = program.owner
            environment["PHONE_DISPLAY_POLICY"] = program.displayPolicy.name
            return Result.Success(Unit)
        }
        return appendHostConfig(args, environment)
    }

    private fun appendHostConfig(args: MutableList<String>, environment: MutableMap<String, String>): Result<Unit, String> {
        environment["NODE_COMPILE_CACHE"] = "/tmp/node-compile-cache"
        val directory = File(app.filesDir, "pi/agent")
        if (!ensureDirectoryExists(directory)) return Result.Failure("Could not prepare the credentials directory.")
        args += listOf("-b", "$directory:/credentials")
        putModelApiKey(environment, readModelApiKey())
        return Result.Success(Unit)
    }

    private fun ensureDirectoryExists(directory: File): Boolean {
        if (directory.isDirectory) return true
        return directory.mkdirs()
    }

    private fun putModelApiKey(environment: MutableMap<String, String>, apiKey: String?) {
        if (apiKey != null) environment["DEEPSEEK_API_KEY"] = apiKey
    }

    private fun readModelApiKey(): String? {
        val text = readModelConfigText()
        val config = appJson.decodeFromString<ModelConfiguration>(text)
        return nonBlankOrNull(config.apiKey)
    }

    private fun readModelConfigText(): String =
        app.assets.open("runtime/model.json").bufferedReader().use { it.readText() }

    private fun nonBlankOrNull(value: String?): String? {
        if (value == null) return null
        return nonBlankValue(value)
    }

    private fun nonBlankValue(value: String): String? =
        if (value.isBlank()) null else value

    private fun appendEnvCommand(program: Program, args: MutableList<String>, environment: Map<String, String>) {
        args += listOf("-w", program.cwd, "/usr/bin/env")
        for (key in environment.keys) {
            if (shouldUnsetEnvKey(key)) args += listOf("-u", key)
        }
    }

    private fun shouldUnsetEnvKey(key: String): Boolean = key.startsWith("PROOT_") || key == "LD_LIBRARY_PATH"
}
