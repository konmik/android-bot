package com.zoffl.mybot.gateway.runtime

import android.app.Application
import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

const val HOST_MOUNT_DIRECTORY = "host"

class LinuxProcesses(
    private val app: Application,
    private val storage: AgentStorage,
    private val installer: AgentInstaller,
    private val groups: AndroidProcessGroups,
    private val ioDispatcher: CoroutineDispatcher,
) : LinuxProcessIO by groups {
    @Serializable
    private data class ModelConfiguration(val apiKey: String? = null)

    private data class Invocation(val arguments: List<String>, val environment: Map<String, String>)

    private sealed class Program(val cwd: String, val command: List<String>) {
        data object Host : Program("/workspace", listOf("/usr/local/bin/node", "/opt/mybot/host.mjs"))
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
        val invocation = withContext(ioDispatcher) {
            captureResult({ it.message ?: "Could not prepare the Linux environment." }) {
                val root = installer.prepare().getOrElse { return@withContext Result.Failure(it) }
                val native = app.applicationInfo.nativeLibraryDir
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
                val args = mutableListOf("$native/libproot_exec.so", "--kill-on-exit", "--link2symlink", "-0", "-r", root.absolutePath,
                    "-b", "/dev", "-b", "/proc", "-b", "/sys")
                args += listOf("-b", "/:/$HOST_MOUNT_DIRECTORY", "-b", "${storage.workspaceDirectory()}:/workspace", "-b", "${storage.projectsDirectory()}:/projects",
                    "-b", "${storage.homeDirectory()}:/root", "-b", "${storage.temporaryDirectory()}:/tmp", "-b", "${storage.sessionsDirectory()}:/sessions")
                val bridge = storage.deviceControlDirectory()
                val socketFile = storage.deviceControlSocketFile()
                if (!bridge.isDirectory || !socketFile.exists() || socketFile.isDirectory) {
                    return@withContext Result.Failure("Device control has not started.")
                }
                args += listOf("-b", "${bridge.absolutePath}:/device-control")
                environment["PHONE_SOCKET"] = "/device-control/control.sock"
                if (program is Program.Shell) {
                    environment["PHONE_OWNER"] = program.owner
                    environment["PHONE_DISPLAY_POLICY"] = program.displayPolicy.name
                }
                if (program == Program.Host) {
                    environment["NODE_COMPILE_CACHE"] = "/tmp/node-compile-cache"
                    val directory = File(app.filesDir, "pi/agent")
                    if (!directory.isDirectory && !directory.mkdirs()) return@withContext Result.Failure("Could not prepare the credentials directory.")
                    args += listOf("-b", "$directory:/credentials")
                    val config = app.assets.open("runtime/model.json").bufferedReader().use {
                        appJson.decodeFromString<ModelConfiguration>(it.readText())
                    }
                    config.apiKey?.takeIf { it.isNotBlank() }?.let { environment["DEEPSEEK_API_KEY"] = it }
                }
                args += listOf("-w", program.cwd, "/usr/bin/env")
                for (key in environment.keys.filter { it.startsWith("PROOT_") || it == "LD_LIBRARY_PATH" }) args += listOf("-u", key)
                Invocation(args + program.command, environment)
            }
        }.getOrElse { return Result.Failure(it) }
        return groups.open(invocation.arguments, invocation.environment, startImmediately = program == Program.Host)
    }
}
