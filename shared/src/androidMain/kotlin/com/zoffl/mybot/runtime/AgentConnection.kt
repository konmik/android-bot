package com.zoffl.mybot.runtime

import android.app.Application
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.settings.ProviderSettings
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

internal class AgentConnection(
    val input: InputStream,
    val output: OutputStream,
    val errors: InputStream?,
    private val shutdown: () -> Unit,
) : Closeable {
    private val closed = AtomicBoolean()

    override fun close() {
        if (closed.compareAndSet(false, true)) shutdown()
    }
}

@Serializable
internal data class TermuxConnectionSettings(
    val port: Int,
    val token: String,
    val sessionId: String,
) {
    companion object {
        fun load(app: Application): TermuxConnectionSettings? {
            val file = File(app.noBackupFilesDir, "termux.json")
            if (!file.exists()) return null
            return appJson.decodeFromString<TermuxConnectionSettings>(file.readText()).also {
                require(it.port in 1..65535) { "Invalid Termux bridge port." }
                require(it.token.matches(Regex("[0-9a-f]{64}"))) { "Invalid Termux bridge token." }
                require(UUID.fromString(it.sessionId).toString() == it.sessionId) { "Invalid Termux session ID." }
            }
        }
    }
}

@Serializable
private data class TermuxSessionRequest(
    val token: String,
    val sessionId: String,
    val project: String?,
    val apiKey: String,
    val type: String = "connect",
)

internal suspend fun openAgentConnection(
    app: Application,
    directory: File?,
    sessionId: String?,
    termux: TermuxConnectionSettings?,
): AgentConnection {
    EmbeddedLinuxSettings.load(app)?.let {
        return openLinuxAgent(app, directory, sessionId ?: it.sessionId)
    }
    if (termux == null) {
        val child = startAgentProcess(app, directory, sessionId)
        return AgentConnection(child.inputStream, child.outputStream, child.errorStream) {
            stopAgentProcess(child, null)
        }
    }
    val socket = Socket()
    try {
        socket.connect(InetSocketAddress("127.0.0.1", termux.port), 10_000)
        socket.tcpNoDelay = true
        val apiKey = ProviderSettings(RuntimeStorage(app.filesDir).agentDirectory).loadKey()
            .ifEmpty { bundledApiKey(app) }
        val request = TermuxSessionRequest(termux.token, sessionId ?: termux.sessionId, directory?.name, apiKey)
        socket.getOutputStream().write((appJson.encodeToString(request) + "\n").toByteArray(Charsets.UTF_8))
        socket.getOutputStream().flush()
        return AgentConnection(socket.getInputStream(), socket.getOutputStream(), null) { socket.close() }
    } catch (error: Exception) {
        socket.close()
        throw error
    }
}
