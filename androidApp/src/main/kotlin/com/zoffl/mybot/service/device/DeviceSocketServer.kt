package com.zoffl.mybot.service.device

import android.util.Log
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.system.Os
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.milliseconds
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.DeviceResponse

class DeviceSocketServer(
    private val storage: AgentStorage,
    private val router: DeviceCommandRouter,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private var listener: LocalServerSocket? = null
    private var boundSocket: LocalSocket? = null
    private val clients = AtomicInteger()
    private val json = Json { explicitNulls = false }
    @Volatile private var startup: Result<Unit, String> = Result.Failure("Device control has not started.")

    fun status(): Result<Unit, String> = startup

    @Synchronized
    fun start(): Result<Unit, String> {
        val result = bind()
        startup = result
        return result
    }

    private fun bind(): Result<Unit, String> {
        val directory = storage.deviceControl
        if (!directory.isDirectory && !directory.mkdirs()) return Result.Failure("Could not create the device control socket directory.")
        try {
            Os.chmod(directory.absolutePath, 448)
            if (listener == null) {
                val path = storage.deviceControlSocket
                if (path.exists() && !path.delete()) return Result.Failure("Could not replace the device control socket.")
                val socket = LocalSocket()
                var bound = false
                try {
                    socket.bind(LocalSocketAddress(path.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                    val server = LocalServerSocket(socket.fileDescriptor)
                    Os.chmod(path.absolutePath, 384)
                    boundSocket = socket
                    listener = server
                    bound = true
                    scope.launch { accept(server) }
                } finally {
                    if (!bound) captureResult("Could not close device socket.") { socket.close() }.handleFailure { Log.w("DeviceSocketServer", it) }
                }
            }
            return Result.Success(Unit)
        } catch (error: Exception) {
            return Result.Failure(error.message ?: "Could not start the device control socket.")
        }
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
            val source = readRequest(socket.inputStream).getOrElse {
                writeResponse(socket, DeviceResponse(id, false, error = it))
                return@coroutineScope
            }
            val request = captureResult({ error -> DeviceError("invalid_request", error.message ?: "Invalid request.") }) {
                json.decodeFromString<DeviceRequest>(source)
            }.getOrElse {
                writeResponse(socket, DeviceResponse(id, false, error = it))
                return@coroutineScope
            }
            id = request.id
            val invalid = when {
                request.id.length !in 1..128 || request.owner.length !in 1..128 -> "Invalid request identity."
                request.timeoutMs !in 1..120_000 -> "timeoutMs must be between 1 and 120000."
                request.command !in commands -> "Unknown device command."
                else -> null
            }
            if (invalid != null) {
                writeResponse(socket, DeviceResponse(id, false, error = DeviceError("invalid_request", invalid)))
                return@coroutineScope
            }
            socket.soTimeout = 0
            val operation = async {
                try {
                    when (val result = withTimeout(request.timeoutMs.milliseconds) { router.execute(request) }) {
                        is Result.Success -> DeviceResponse(id, true, result.value)
                        is Result.Failure -> DeviceResponse(id, false, error = result.error)
                    }
                } catch (_: TimeoutCancellationException) {
                    DeviceResponse(id, false, error = DeviceError("timeout", "The device command timed out."))
                } catch (_: CancellationException) {
                    DeviceResponse(id, false, error = DeviceError("cancelled", "Device control was stopped."))
                } catch (error: Exception) {
                    DeviceResponse(id, false, error = DeviceError("failed", error.message ?: "The device command failed."))
                }
            }
            val disconnected = launch(ioDispatcher) {
                try { socket.inputStream.read() } catch (_: Exception) { }
                operation.cancel()
            }
            try { writeResponse(socket, operation.await()) }
            finally {
                socket.close()
                disconnected.cancel()
            }
        } catch (error: Exception) {
            writeResponse(socket, DeviceResponse(id, false, error = DeviceError("invalid_request", error.message ?: "Invalid request.")))
        }
    }

    private fun writeResponse(socket: LocalSocket, response: DeviceResponse) =
        captureResult("Could not write device response.") {
            socket.outputStream.write((json.encodeToString(response) + "\n").toByteArray())
            socket.outputStream.flush()
        }.handleFailure { Log.w("DeviceSocketServer", it) }

    private fun readRequest(input: InputStream): Result<String, DeviceError> {
        val bytes = ByteArrayOutputStream()
        while (bytes.size() <= 65_536) {
            val value = input.read()
            if (value == -1) return Result.Failure(DeviceError("invalid_request", "Incomplete request."))
            if (value == 10) return Result.Success(bytes.toString("UTF-8"))
            bytes.write(value)
        }
        return Result.Failure(DeviceError("invalid_request", "Device request is too large."))
    }

    private val commands = setOf("apps", "search-config", "batch", "projects", "schedule", "notification", "status", "type", "editor-action", "tap", "long-press", "swipe", "press", "intent", "wait", "screenshot", "release")
}
