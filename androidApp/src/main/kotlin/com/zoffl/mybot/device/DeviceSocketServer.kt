package com.zoffl.mybot.device

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.system.Os
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.milliseconds

internal class DeviceSocketServer(private val router: DeviceCommandRouter) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var listener: LocalServerSocket? = null
    private var boundSocket: LocalSocket? = null
    private val clients = AtomicInteger()
    private val json = Json { explicitNulls = false }

    @Synchronized
    fun start(context: Context): File {
        val directory = File(context.filesDir, "device-control").apply { mkdirs() }
        Os.chmod(directory.absolutePath, 448)
        if (listener == null) {
            val path = File(directory, "control.sock")
            check(!path.exists() || path.delete()) { "Could not replace the device control socket." }
            val socket = LocalSocket()
            try {
                socket.bind(LocalSocketAddress(path.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                val server = LocalServerSocket(socket.fileDescriptor)
                Os.chmod(path.absolutePath, 384)
                boundSocket = socket
                listener = server
                scope.launch { accept(server) }
            } catch (error: Exception) {
                socket.close()
                throw error
            }
        }
        return directory
    }

    private fun accept(server: LocalServerSocket) {
        while (true) {
            val socket = try { server.accept() } catch (_: Exception) { return }
            if (clients.incrementAndGet() > 32) {
                clients.decrementAndGet()
                socket.close()
                continue
            }
            scope.launch {
                try { serve(socket) } finally { clients.decrementAndGet(); socket.close() }
            }
        }
    }

    private suspend fun serve(socket: LocalSocket) = coroutineScope {
        if (socket.peerCredentials.uid != Process.myUid()) return@coroutineScope
        var id = ""
        try {
            socket.soTimeout = 5_000
            val request = json.decodeFromString<DeviceRequest>(readRequest(socket.inputStream))
            id = request.id
            require(request.id.length in 1..128 && request.owner.length in 1..128) { "Invalid request identity." }
            require(request.timeoutMs in 1..120_000) { "timeoutMs must be between 1 and 120000." }
            require(request.command in commands) { "Unknown device command." }
            socket.soTimeout = 0
            val operation = async {
                try {
                    val result = withTimeout(request.timeoutMs.milliseconds) { router.execute(request) }
                    DeviceResponse(id, true, result)
                } catch (_: TimeoutCancellationException) {
                    DeviceResponse(id, false, error = DeviceError("timeout", "The device command timed out."))
                } catch (_: CancellationException) {
                    DeviceResponse(id, false, error = DeviceError("cancelled", "Device control was stopped."))
                } catch (error: DeviceFailure) {
                    DeviceResponse(id, false, error = DeviceError(error.code, error.message ?: error.code, error.details))
                } catch (error: Exception) {
                    DeviceResponse(id, false, error = DeviceError("failed", error.message ?: "The device command failed."))
                }
            }
            val disconnected = launch(Dispatchers.IO) {
                try { socket.inputStream.read() } catch (_: Exception) { }
                operation.cancel()
            }
            try {
                val response = operation.await()
                socket.outputStream.write((json.encodeToString(response) + "\n").toByteArray())
                socket.outputStream.flush()
            } finally {
                socket.close()
                disconnected.cancel()
            }
        } catch (error: Exception) {
            runCatching {
                val response = DeviceResponse(id, false, error = DeviceError("invalid_request", error.message ?: "Invalid request."))
                socket.outputStream.write((json.encodeToString(response) + "\n").toByteArray())
                socket.outputStream.flush()
            }
        }
    }

    private fun readRequest(input: InputStream): String {
        val bytes = ByteArrayOutputStream()
        while (bytes.size() <= 65_536) {
            val value = input.read()
            if (value == -1) throw IllegalArgumentException("Incomplete request.")
            if (value == 10) return bytes.toString("UTF-8")
            bytes.write(value)
        }
        throw IllegalArgumentException("Device request is too large.")
    }

    private val commands = setOf("search", "batch", "projects", "schedule", "notification", "status", "type", "editor-action", "tap", "long-press", "swipe", "press", "intent", "wait", "screenshot", "release")
}
