package com.zoffl.mybot.service.device

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.system.Os
import android.util.Log
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.decodeDeviceRequest
import com.zoffl.mybot.gateway.device.encodeDeviceResponse
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class DeviceSocketServer(
    private val storage: AgentStorage,
    private val router: DeviceCommandRouter,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private var scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val gate = Mutex()
    private var listener: LocalServerSocket? = null
    private var boundSocket: LocalSocket? = null
    private val clients = AtomicInteger()
    private val mutableState = MutableStateFlow<Result<Unit, String>>(Result.Failure("Device control has not started."))
    val state: StateFlow<Result<Unit, String>> = mutableState.asStateFlow()

    fun status(): Result<Unit, String> = mutableState.value

    suspend fun start(): Result<Unit, String> = withContext(ioDispatcher) {
        gate.withLock {
            val result = bindLocked()
            mutableState.value = result
            result
        }
    }

    suspend fun close() = withContext(ioDispatcher) {
        gate.withLock {
            val server = listener
            val socket = boundSocket
            listener = null
            boundSocket = null
            scope.cancel()
            scope = CoroutineScope(SupervisorJob() + ioDispatcher)
            server?.let { captureResult("Could not close server socket.") { it.close() }.handleFailure { Log.w("DeviceSocketServer", it) } }
            socket?.let { captureResult("Could not close bound socket.") { it.close() }.handleFailure { Log.w("DeviceSocketServer", it) } }
            mutableState.value = Result.Failure("Device control stopped.")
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
                if (listener === server) mutableState.value = Result.Failure(error.message ?: "Device control socket stopped.")
                return
            }
            if (clients.incrementAndGet() > 32) {
                clients.decrementAndGet()
                closeSocket(socket)
                continue
            }
            scope.launch {
                try { serve(socket) }
                finally { clients.decrementAndGet(); closeSocket(socket) }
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
            val request = decodeDeviceRequest(source).getOrElse { wire ->
                writeResponse(socket, encodeDeviceResponse(wire.id, Result.Failure(wire.error)))
                return@coroutineScope
            }
            id = request.id
            socket.soTimeout = 0
            var peerDisconnected = false
            val operation = async {
                try {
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
            val disconnected = launch(ioDispatcher) {
                try { socket.inputStream.read() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
                peerDisconnected = true
                operation.cancel()
            }
            try {
                writeResponse(socket, encodeDeviceResponse(id, operation.await()))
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
