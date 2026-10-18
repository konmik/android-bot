package com.zoffl.mybot.runtime

import android.app.Application
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.settings.ProviderSettings
import java.io.File
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
internal data class EmbeddedLinuxSettings(val sessionId: String) {
    companion object {
        fun load(app: Application): EmbeddedLinuxSettings? {
            val file = File(app.noBackupFilesDir, "embedded-linux.json")
            if (!file.exists()) return null
            return appJson.decodeFromString<EmbeddedLinuxSettings>(file.readText()).also {
                require(UUID.fromString(it.sessionId).toString() == it.sessionId) { "Invalid Linux session ID." }
            }
        }
    }
}

@Serializable
private data class LinuxInitialize(val cwd: String, val type: String = "initialize")

internal fun linuxProcess(app: Application, command: List<String>, variables: Map<String, String> = emptyMap()): Process {
    val native = app.applicationInfo.nativeLibraryDir
    val root = File(app.filesDir, "linux/rootfs")
    check(File(root, "usr/local/bin/node").isFile) { "The embedded Linux environment is not installed." }
    val process = ProcessBuilder(listOf(
        "$native/libproot_exec.so", "--link2symlink", "-0", "-r", root.absolutePath,
        "-b", "/dev", "-b", "/proc", "-b", "/sys", "-w", "/root",
        "/usr/bin/env", "-i", "HOME=/root", "PATH=/usr/local/bin:/usr/bin:/bin",
        "TMPDIR=/tmp", "SHELL=/bin/bash", "LANG=C.UTF-8",
    ) + variables.map { (key, value) -> "$key=$value" } + command).directory(app.filesDir)
    process.environment().putAll(mapOf(
        "LD_LIBRARY_PATH" to native,
        "PROOT_LOADER" to "$native/libproot_loader.so",
        "PROOT_LOADER_32" to "$native/libproot_loader32.so",
        "PROOT_TMP_DIR" to app.cacheDir.absolutePath,
    ))
    return process.start()
}

internal suspend fun openLinuxAgent(app: Application, directory: File?, sessionId: String): AgentConnection {
    val root = File(app.filesDir, "linux/rootfs")
    val workspace = if (directory == null) "/workspace" else "/projects/${directory.name}"
    check(File(root, workspace.removePrefix("/")).let { it.isDirectory || it.mkdirs() }) { "Could not create the Linux workspace." }
    File(root, "tmp").mkdirs()
    File(root, "root").mkdirs()
    val agent = "/sessions/$sessionId"
    File(root, agent.removePrefix("/")).mkdirs()
    val key = ProviderSettings(RuntimeStorage(app.filesDir).agentDirectory).loadKey().ifEmpty { bundledApiKey(app) }
    val child = linuxProcess(app, listOf(
        "/usr/local/bin/node", "--import", "/opt/pi/packages/coding-agent/src/experimental/source-resolver.ts",
        "/opt/mybot/worker.mjs",
    ), mapOf("PI_DURABLE_SOURCE" to "/opt/pi", "PI_CODING_AGENT_DIR" to agent, "DEEPSEEK_API_KEY" to key))
    try {
        child.outputStream.write((appJson.encodeToString(LinuxInitialize(workspace)) + "\n").toByteArray())
        child.outputStream.flush()
    } catch (error: Exception) {
        child.destroy()
        throw error
    }
    return AgentConnection(child.inputStream, child.outputStream, child.errorStream) { stopAgentProcess(child, null) }
}
