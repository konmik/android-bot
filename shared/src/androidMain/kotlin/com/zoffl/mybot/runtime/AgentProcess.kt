package com.zoffl.mybot.runtime

import android.app.Application
import android.system.Os
import java.io.BufferedWriter
import java.io.File
import java.util.concurrent.TimeUnit
import com.zoffl.mybot.serialization.appJson
import kotlinx.serialization.Serializable
import com.zoffl.mybot.settings.ProviderSettings

private val preparedRuntimes = mutableSetOf<String>()

internal fun startAgentProcess(app: Application, directory: File? = null, sessionId: String? = null): Process {
    val storage = RuntimeStorage(app.filesDir)
    val runtimeDirectory = File(app.filesDir, "runtime/agent")
    val certificate = File(app.filesDir, "runtime/node/cert.pem")
    val nativeDirectory = app.applicationInfo.nativeLibraryDir
    val binDirectory = File(app.filesDir, "runtime/bin").apply { mkdirs() }
    synchronized(preparedRuntimes) {
        if (runtimeDirectory.absolutePath !in preparedRuntimes) {
            unpack(app, "runtime/agent", runtimeDirectory)
            unpack(app, "runtime/node/cert.pem", certificate)
            for ((name, library) in mapOf("bash" to "libbash_exec.so", "node" to "libnode_exec.so")) {
                val command = File(binDirectory, name)
                val executable = "$nativeDirectory/$library"
                if (runCatching { Os.readlink(command.absolutePath) }.getOrNull() != executable) {
                    command.delete()
                    Os.symlink(executable, command.absolutePath)
                }
            }
            preparedRuntimes.add(runtimeDirectory.absolutePath)
        }
    }
    val workspace = (directory ?: File(app.filesDir, "workspace")).apply {
        check(isDirectory || mkdirs()) { "Could not create the workspace folder." }
    }
    val sessionDirectory = storage.sessionsDirectory.apply { mkdirs() }
    val agentDirectory = storage.agentDirectory.apply { mkdirs() }
    ProviderSettings(agentDirectory).initialize()
    val builder = ProcessBuilder(
        "$nativeDirectory/libnode_exec.so", File(runtimeDirectory, "dist/bundle/rpc-entry.js").absolutePath,
        "--mode", "rpc", "--provider", "deepseek", "--model", "deepseek-chat",
        "--no-extensions", "--no-skills", "--no-prompt-templates", "--no-themes",
        "--skill", File(runtimeDirectory, "skills/web-search").absolutePath,
        "--session-dir", sessionDirectory.absolutePath,
    ).directory(workspace)
    if (sessionId != null) builder.command().addAll(listOf("--session-id", sessionId))
    builder.environment().putAll(mapOf(
        "LD_LIBRARY_PATH" to nativeDirectory,
        "PI_PACKAGE_DIR" to runtimeDirectory.absolutePath,
        "PI_CODING_AGENT_DIR" to agentDirectory.absolutePath,
        "HOME" to app.filesDir.absolutePath,
        "TMPDIR" to app.cacheDir.absolutePath,
        "PATH" to "${binDirectory.absolutePath}:${builder.environment()["PATH"] ?: "/system/bin"}",
        "SHELL" to File(binDirectory, "bash").absolutePath,
        "DEEPSEEK_API_KEY" to bundledApiKey(app),
        "NODE_EXTRA_CA_CERTS" to certificate.absolutePath,
    ))
    return builder.start()
}

private fun unpack(app: Application, assetPath: String, destination: File) {
    val assets = app.assets
    val children = assets.list(assetPath).orEmpty()
    if (children.isEmpty()) {
        destination.parentFile?.mkdirs()
        assets.open(assetPath).use { input -> destination.outputStream().use { input.copyTo(it) } }
    } else {
        destination.mkdirs()
        children.forEach { unpack(app, "$assetPath/$it", File(destination, it)) }
    }
}

internal fun stopAgentProcess(child: Process?, writer: BufferedWriter?) {
    Thread {
        runCatching { writer?.close() }
        child?.destroy()
        if (child != null && !child.waitFor(2, TimeUnit.SECONDS)) child.destroyForcibly()
    }.start()
}

private fun bundledApiKey(app: Application): String =
    app.assets.open("runtime/model.json").bufferedReader().use {
        appJson.decodeFromString<ModelConfiguration>(it.readText()).apiKey
    }

@Serializable
private data class ModelConfiguration(val apiKey: String)
