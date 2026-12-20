package com.zoffl.mybot.service.device

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.system.Os
import android.util.Log
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DeviceResult
import com.zoffl.mybot.gateway.device.decodeDeviceRequest
import com.zoffl.mybot.gateway.device.encodeDeviceResponse
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

data class DeviceSocketServerState(
    val status: Result<Unit, String> = Result.Failure("Device control has not started."),
    val activeClients: Set<String> = emptySet(),
)

class DeviceSocketServer(
    private val storage: AgentStorage,
    private val router: DeviceCommandRouter,
    private val dispatchers: AppDispatchers,
) {
    private var scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val gate = Mutex()
    private var listener: LocalServerSocket? = null
    private var boundSocket: LocalSocket? = null
    private val stateful: Stateful<DeviceSocketServerState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = DeviceSocketServerState(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<DeviceSocketServerState> = stateful.state

    fun status(): Result<Unit, String> = state.value.status

    suspend fun start(): Result<Unit, String> = withContext(dispatchers.io) {
        gate.withLock {
            val result = bindLocked()
            stateful.update { copy(status = result) }
            result
        }
    }

    suspend fun close() = withContext(dispatchers.io) {
        gate.withLock {
            val server = listener
            val socket = boundSocket
            listener = null
            boundSocket = null
            scope.cancel()
            scope = CoroutineScope(SupervisorJob() + dispatchers.io)
            server?.let { captureResult("Could not close server socket.") { it.close() }.handleFailure { Log.w("DeviceSocketServer", it) } }
            socket?.let { captureResult("Could not close bound socket.") { it.close() }.handleFailure { Log.w("DeviceSocketServer", it) } }
            stateful.update { copy(status = Result.Failure("Device control stopped.")) }
        }
    }

    private fun bindLocked(): Result<Unit, String> {
        val directory = storage.deviceControlDirectory()
        if (!directory.isDirectory && !directory.mkdirs()) return Result.Failure("Could not create the device control socket directory.")
        try {
            Os.chmod(directory.absolutePath, 448)
            if (listener == null) {
                val path = storage.deviceControlSocketFile()
                if (path.exists() && !path.delete()) return Result.Failure("Could not replace the device control socket.")
                val socket = LocalSocket()
                var server: LocalServerSocket? = null
                var bound = false
                try {
                    socket.bind(LocalSocketAddress(path.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                    server = LocalServerSocket(socket.fileDescriptor)
                    Os.chmod(path.absolutePath, 384)
                    boundSocket = socket
                    listener = server
                    bound = true
                    val activeServer = server
                    scope.launch { accept(activeServer) }
                } finally {
                    if (!bound) {
                        server?.let { captureResult("Could not close server socket.") { it.close() }.handleFailure { Log.w("DeviceSocketServer", it) } }
                        captureResult("Could not close device socket.") { socket.close() }.handleFailure { Log.w("DeviceSocketServer", it) }
                    }
                }
            }
            return Result.Success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return Result.Failure(error.message ?: "Could not start the device control socket.")
        }
    }

    private suspend fun accept(server: LocalServerSocket) {
        while (currentCoroutineContext().isActive) {
            val socket = try {
                server.accept()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (listener === server) stateful.update { copy(status = Result.Failure(error.message ?: "Device control socket stopped.")) }
                return
            }
            val clientId = UUID.randomUUID().toString()
            stateful.update {
                if (activeClients.size >= 32) this
                else copy(activeClients = activeClients + clientId)
            }
            if (clientId !in state.value.activeClients) {
                closeSocket(socket)
                continue
            }
            scope.launch {
                try { serve(socket) }
                finally {
                    stateful.update { copy(activeClients = activeClients - clientId) }
                    closeSocket(socket)
                }
            }
        }
    }

    private suspend fun serve(socket: LocalSocket) = coroutineScope {
        if (socket.peerCredentials.uid != Process.myUid()) return@coroutineScope
        var id = ""
        try {
            socket.soTimeout = 5_000
            val source = readRequest(socket.inputStream).getOrElse {
                writeResponse(socket, encodeDeviceResponse(id, Result.Failure(it)))
                return@coroutineScope
            }
            val request = decodeDeviceRequest(source, deferAuthorizedErrors = true).getOrElse { wire ->
                writeResponse(socket, encodeDeviceResponse(wire.id, Result.Failure(wire.error)))
                return@coroutineScope
            }
            id = request.id
            socket.soTimeout = 0
            var peerDisconnected = false
            var outcome: Result<DeviceResult, DeviceError> = Result.Failure(DeviceError("cancelled", "Device control was stopped."))
            val operation = launch {
                outcome = try {
                    withTimeout(request.timeoutMs.milliseconds) { router.execute(request) }
                } catch (_: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    Result.Failure(DeviceError("timeout", "The device command timed out."))
                } catch (cancelled: CancellationException) {
                    if (!peerDisconnected) throw cancelled
                    Result.Failure(DeviceError("cancelled", "Device control was stopped."))
                } catch (error: Exception) {
                    Result.Failure(DeviceError("failed", error.message ?: "The device command failed."))
                }
            }
            val disconnected = launch(dispatchers.io) {
                try { socket.inputStream.read() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
                peerDisconnected = true
                operation.cancel()
            }
            try {
                operation.join()
                writeResponse(socket, encodeDeviceResponse(id, outcome))
            } finally {
                closeSocket(socket)
                disconnected.cancel()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            writeResponse(socket, encodeDeviceResponse(id, Result.Failure(DeviceError("invalid_request", error.message ?: "Invalid request."))))
        }
    }

    private fun closeSocket(socket: LocalSocket) {
        captureResult("Could not close device socket.") { socket.close() }.handleFailure { Log.w("DeviceSocketServer", it) }
    }

    private fun writeResponse(socket: LocalSocket, payload: String) =
        captureResult("Could not write device response.") {
            socket.outputStream.write((payload + "\n").toByteArray())
            socket.outputStream.flush()
        }.handleFailure { Log.w("DeviceSocketServer", it) }

    private suspend fun readRequest(input: InputStream): Result<String, DeviceError> {
        val bytes = ByteArrayOutputStream()
        while (bytes.size() <= 65_536) {
            currentCoroutineContext().ensureActive()
            val value = input.read()
            if (value == -1) return Result.Failure(DeviceError("invalid_request", "Incomplete request."))
            if (value == 10) return Result.Success(bytes.toString("UTF-8"))
            bytes.write(value)
        }
        return Result.Failure(DeviceError("invalid_request", "Device request is too large."))
    }
}
