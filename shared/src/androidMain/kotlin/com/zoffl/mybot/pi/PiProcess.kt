package com.zoffl.mybot.pi

import android.app.Application
import android.system.Os
import java.io.BufferedWriter
import java.io.File
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import com.zoffl.mybot.settings.DeepSeekSettings

internal fun startPiProcess(app: Application): Process {
    val piDirectory = File(app.filesDir, "pi-runtime/pi")
    unpack(app, "pi-runtime/pi", piDirectory)
    val certificate = File(app.filesDir, "pi-runtime/node/cert.pem")
    unpack(app, "pi-runtime/node/cert.pem", certificate)
    val nativeDirectory = app.applicationInfo.nativeLibraryDir
    val binDirectory = File(app.filesDir, "pi-runtime/bin").apply { mkdirs() }
    for ((name, library) in mapOf("bash" to "libbash_exec.so", "node" to "libnode_exec.so")) {
        val command = File(binDirectory, name)
        val executable = "$nativeDirectory/$library"
        if (runCatching { Os.readlink(command.absolutePath) }.getOrNull() != executable) {
            command.delete()
            Os.symlink(executable, command.absolutePath)
        }
    }
    val workspace = File(app.filesDir, "workspace").apply { mkdirs() }
    val sessionDirectory = File(app.filesDir, "pi-sessions").apply { mkdirs() }
    val agentDirectory = File(app.filesDir, "pi-agent").apply { mkdirs() }
    DeepSeekSettings(agentDirectory).initialize()
    val builder = ProcessBuilder(
        "$nativeDirectory/libnode_exec.so", File(piDirectory, "dist/bundle/rpc-entry.js").absolutePath,
        "--mode", "rpc", "--provider", "deepseek", "--model", "deepseek-chat",
        "--no-extensions", "--no-skills", "--no-prompt-templates", "--no-themes",
        "--skill", File(piDirectory, "skills/web-search").absolutePath,
        "--session-dir", sessionDirectory.absolutePath,
    ).directory(workspace)
    builder.environment().putAll(mapOf(
        "LD_LIBRARY_PATH" to nativeDirectory,
        "PI_PACKAGE_DIR" to piDirectory.absolutePath,
        "PI_CODING_AGENT_DIR" to agentDirectory.absolutePath,
        "HOME" to app.filesDir.absolutePath,
        "TMPDIR" to app.cacheDir.absolutePath,
        "PATH" to "${binDirectory.absolutePath}:${builder.environment()["PATH"] ?: "/system/bin"}",
        "SHELL" to File(binDirectory, "bash").absolutePath,
        "DEEPSEEK_API_KEY" to bundledDeepSeekKey(app),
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

internal fun stopPiProcess(child: Process?, writer: BufferedWriter?) {
    Thread {
        runCatching { writer?.close() }
        child?.destroy()
        if (child != null && !child.waitFor(2, TimeUnit.SECONDS)) child.destroyForcibly()
    }.start()
}

private fun bundledDeepSeekKey(app: Application): String =
    app.assets.open("pi-runtime/deepseek.json").bufferedReader().use {
        JSONObject(it.readText()).getString("apiKey")
    }
