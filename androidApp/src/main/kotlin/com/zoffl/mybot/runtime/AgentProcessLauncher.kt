package com.zoffl.mybot.runtime

import com.zoffl.mybot.BuildConfig
import android.app.Application
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.settings.ProviderSettings
import com.zoffl.mybot.device.DeviceControl
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable


@Serializable
private data class ModelConfiguration(val apiKey: String? = null)

internal class AgentProcessLauncher(
    private val app: Application,
    private val storage: AgentStorage,
    private val providerSettings: ProviderSettings,
    private val installer: AgentInstaller,
) {
    suspend fun openShell(cwd: String, command: String, owner: String): Process = withContext(Dispatchers.IO) {
        launch(null, UUID.randomUUID().toString(), owner, cwd, listOf("/bin/bash", "-c", "read -r token && exec /bin/bash -lc \"$1\"", "mybot-schedule", command))
    }

    internal suspend fun launch(directory: File?, sessionId: String, deviceOwner: String, linuxDirectory: String?, command: List<String>): Process = withContext(Dispatchers.IO) {
        require(UUID.fromString(sessionId).toString() == sessionId) { "Invalid conversation ID." }
        val root = installer.prepare()
        val workspace = linuxDirectory ?: if (directory == null) "/workspace" else "/projects/${directory.name}"
        val working = if (directory == null) storage.workspace else File(storage.projects, directory.name)
        check(working.isDirectory || working.mkdirs()) { "Could not create the workspace." }
        val session = File(storage.sessions, sessionId).apply { mkdirs() }
        val credentials = File(app.filesDir, "pi/agent").apply { mkdirs() }
        providerSettings.initialize()
        val native = app.applicationInfo.nativeLibraryDir
        val key = app.assets.open("runtime/model.json").bufferedReader().use {
            appJson.decodeFromString<ModelConfiguration>(it.readText()).apiKey
        }
        val bindings = listOf("/dev", "/proc", "/sys") + listOf(
            storage.sessions.absolutePath + ":/sessions",
            storage.projects.absolutePath + ":/projects",
            storage.workspace.absolutePath + ":/workspace",
            storage.home.absolutePath + ":/root",
            storage.temporary.absolutePath + ":/tmp",
            credentials.absolutePath + ":/credentials",
            DeviceControl.start(app).absolutePath + ":/device-control",
        )
        val builder = ProcessBuilder(listOf("/system/bin/setsid", "$native/libproot_exec.so", "--link2symlink", "-0", "-r", root.absolutePath) +
            bindings.flatMap { listOf("-b", it) } + listOf(
                "-w", workspace, "/usr/bin/env", "-i", "HOME=/root", "PATH=/usr/local/bin:/usr/bin:/bin",
                "TMPDIR=/tmp", "SHELL=/bin/bash", "LANG=C.UTF-8", "PI_DURABLE_SOURCE=/opt/pi",
                "PI_CODING_AGENT_DIR=/sessions/${session.name}", "APP_NAME=${BuildConfig.APP_NAME}",
                "PHONE_OWNER=$deviceOwner", "PHONE_SOCKET=/device-control/control.sock",
            ) + listOfNotNull(key?.takeIf { it.isNotBlank() }?.let { "DEEPSEEK_API_KEY=$it" }) + command).directory(app.filesDir)
        builder.environment().clear()
        builder.environment().putAll(mapOf(
            "LD_LIBRARY_PATH" to native, "PROOT_LOADER" to "$native/libproot_loader.so",
            "PROOT_LOADER_32" to "$native/libproot_loader32.so", "PROOT_TMP_DIR" to app.cacheDir.absolutePath,
        ))
        val child = try { builder.start() } catch (error: Exception) {
            DeviceControl.unregister(deviceOwner)
            throw error
        }
        child
    }

}