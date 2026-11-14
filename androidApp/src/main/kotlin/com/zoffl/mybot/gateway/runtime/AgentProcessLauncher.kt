package com.zoffl.mybot.gateway.runtime

import java.io.BufferedReader
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.BuildConfig
import android.app.Application
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.gateway.settings.ProviderSettings
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.service.device.DeviceSocketServer
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable


@Serializable
private data class ModelConfiguration(val apiKey: String? = null)

class AgentProcessLauncher(
    private val app: Application,
    private val storage: AgentStorage,
    private val providerSettings: ProviderSettings,
    private val installer: AgentInstaller,
    private val deviceControl: AndroidDeviceControl,
    private val socketServer: DeviceSocketServer,
    private val ioDispatcher: CoroutineDispatcher,
) {
    suspend fun openShell(cwd: String, command: String, owner: String): Result<Process, String> = withContext(ioDispatcher) {
        launch(null, UUID.randomUUID().toString(), owner, cwd, listOf("/bin/bash", "-c", "read -r token && exec /bin/bash -lc \"$1\"", "mybot-schedule", command))
    }

    suspend fun launch(directory: File?, sessionId: String, deviceOwner: String, linuxDirectory: String?, command: List<String>): Result<Process, String> = withContext(ioDispatcher) {
        val valid = captureResult("Invalid conversation ID.") { UUID.fromString(sessionId).toString() == sessionId }.getOrElse { return@withContext Result.Failure(it) }
        if (!valid) return@withContext Result.Failure("Invalid conversation ID.")
        val root = installer.prepare().getOrElse { return@withContext Result.Failure(it) }
        captureResult({ it.message ?: "Could not prepare the agent process." }) {
        val workspace = linuxDirectory ?: if (directory == null) "/workspace" else "/projects/${directory.name}"
        val working = if (directory == null) storage.workspace else File(storage.projects, directory.name)
        if (!working.isDirectory && !working.mkdirs()) return@withContext Result.Failure("Could not create the workspace.")
        val session = File(storage.sessions, sessionId).apply { mkdirs() }
        val credentials = File(app.filesDir, "pi/agent").apply { mkdirs() }
        providerSettings.initialize().getOrElse { return@withContext Result.Failure(it) }
        val native = app.applicationInfo.nativeLibraryDir
        val key = BufferedReader(app.assets.open("runtime/model.json").reader()).use {
            appJson.decodeFromString<ModelConfiguration>(it.readText()).apiKey
        }
        val bindings = listOf("/dev", "/proc", "/sys", "/:/host") + listOf(
            storage.sessions.absolutePath + ":/sessions",
            storage.projects.absolutePath + ":/projects",
            storage.workspace.absolutePath + ":/workspace",
            storage.home.absolutePath + ":/root",
            storage.temporary.absolutePath + ":/tmp",
            credentials.absolutePath + ":/credentials",
            socketServer.directory().getOrElse { return@withContext Result.Failure(it) }.absolutePath + ":/device-control",
        )
        val builder = ProcessBuilder(listOf("/system/bin/setsid", "$native/libproot_exec.so", "--link2symlink", "-0", "-r", root.absolutePath) +
            bindings.flatMap { listOf("-b", it) } + listOf(
                "-w", workspace, "/usr/bin/env", "-i", "HOME=/root", "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/opt/search/python/bin",
                "TMPDIR=/tmp", "NODE_COMPILE_CACHE=/tmp/node-compile-cache", "SHELL=/bin/bash", "LANG=C.UTF-8", "PI_DURABLE_SOURCE=/opt/pi",
                "PI_CODING_AGENT_DIR=/sessions/${session.name}", "APP_NAME=${BuildConfig.APP_NAME}",
                "PHONE_OWNER=$deviceOwner", "PHONE_SOCKET=/device-control/control.sock",
            ) + listOfNotNull(key?.takeIf { it.isNotBlank() }?.let { "DEEPSEEK_API_KEY=$it" }) + command).directory(app.filesDir)
        builder.environment().clear()
        builder.environment().putAll(mapOf(
            "LD_LIBRARY_PATH" to native, "PROOT_LOADER" to "$native/libproot_loader.so",
            "PROOT_LOADER_32" to "$native/libproot_loader32.so", "PROOT_TMP_DIR" to app.cacheDir.absolutePath,
        ))
        captureResult({ it.message ?: "Could not start the agent process." }) { builder.start() }.also {
            if (it is Result.Failure) deviceControl.unregister(deviceOwner)
        }
        }.getOrElse { return@withContext Result.Failure(it) }
    }

}
