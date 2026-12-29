package com.zoffl.android.bot.service.device

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.system.Os
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DeviceResult
import com.zoffl.android.bot.gateway.device.IncomingDeviceRequest
import com.zoffl.android.bot.gateway.device.decodeDeviceRequest
import com.zoffl.android.bot.gateway.device.encodeDeviceResponse
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import com.zoffl.android.bot.util.stateful
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.InputStream
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
import kotlinx.coroutines.runInterruptible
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
    private val stateful: Stateful<DeviceSocketServerState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = DeviceSocketServerState(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<DeviceSocketServerState> = stateful.state

    suspend fun start(): Result<Unit, String> = withContext(dispatchers.io) {
        gate.withLock {
            val result = bindLocked()
            stateful.update { copy(status = result) }
            result
        }
    }

    @Suppress("unused")
    suspend fun close() = withContext(dispatchers.io) {
        gate.withLock { closeLocked() }
    }

    private fun closeLocked() {
        val server = listener
        listener = null
        scope.cancel()
        scope = CoroutineScope(SupervisorJob() + dispatchers.io)
        closeServerIfOpen(server)
        removeSocketFile()
        stateful.update { copy(status = Result.Failure("Device control stopped.")) }
    }

    private fun removeSocketFile() {
        val path = storage.deviceControlSocketFile()
        if (path.exists() && !path.isDirectory) path.delete()
    }

    private fun closeServerIfOpen(server: LocalServerSocket?) {
        if (server != null) closeServerSocket(server)
    }

    private fun bindLocked(): Result<Unit, String> {
        val directory = prepareSocketDirectory()
            ?: return Result.Failure("Could not create the device control socket directory.")
        return try {
            Os.chmod(directory.absolutePath, 448)
            if (listener == null) openListenerLocked() else Result.Success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Failure(error.message ?: "Could not start the device control socket.")
        }
    }

    private fun prepareSocketDirectory(): File? {
        val directory = storage.deviceControlDirectory()
        return if (directory.isDirectory || directory.mkdirs()) directory else null
    }

    private fun openListenerLocked(): Result<Unit, String> {
        val path = storage.deviceControlSocketFile()
        if (path.exists() && !path.delete()) return Result.Failure("Could not replace the device control socket.")
        return bindServerSocket(path.absolutePath)
    }

    private fun bindServerSocket(socketPath: String): Result<Unit, String> {
        var duplicated: FileDescriptor? = null
        var server: LocalServerSocket? = null
        var bound = false
        try {
            duplicated = bindAndDuplicateSocket(socketPath)
            server = LocalServerSocket(duplicated)
            Os.chmod(socketPath, 384)
            listener = server
            bound = true
            val activeServer = server
            scope.launch { accept(activeServer) }
            return Result.Success(Unit)
        } finally {
            if (!bound) cleanupUnboundSockets(server, duplicated)
        }
    }

    private fun bindAndDuplicateSocket(socketPath: String): FileDescriptor {
        val socket = LocalSocket()
        return try {
            socket.bind(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
            Os.dup(socket.fileDescriptor)
        } finally {
            closeSocket(socket)
        }
    }

    private fun cleanupUnboundSockets(server: LocalServerSocket?, duplicated: FileDescriptor?) {
        if (server != null) closeServerSocket(server)
        else if (duplicated != null) closeDescriptor(duplicated)
    }

    private fun closeDescriptor(descriptor: FileDescriptor) {
        captureResult("Could not close socket descriptor.") { Os.close(descriptor) }.handleFailure { log { it } }
    }

    private fun closeServerSocket(server: LocalServerSocket) {
        captureResult("Could not close server socket.") { server.close() }.handleFailure { log { it } }
    }

    private suspend fun accept(server: LocalServerSocket) {
        while (acceptOnce(server)) {
            continue
        }
    }

    private suspend fun acceptOnce(server: LocalServerSocket): Boolean =
        currentCoroutineContext().isActive && acceptActiveClient(server)

    private fun acceptActiveClient(server: LocalServerSocket): Boolean {
        val socket = acceptNextSocket(server) ?: return false
        dispatchAcceptedClient(socket)
        return true
    }

    private fun acceptNextSocket(server: LocalServerSocket): LocalSocket? = try {
        server.accept()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        reportAcceptFailure(server, error)
        null
    }

    private fun reportAcceptFailure(server: LocalServerSocket, error: Exception) {
        if (listener === server) {
            val message = acceptFailureMessage(error)
            stateful.update { copy(status = Result.Failure(message)) }
        }
    }

    private fun acceptFailureMessage(error: Exception): String =
        error.message ?: "Device control socket stopped."

    private fun dispatchAcceptedClient(socket: LocalSocket) {
        val clientId = tryAdmitClient()
        if (clientId == null) {
            closeSocket(socket)
            return
        }
        launchClientSession(clientId, socket)
    }

    private fun tryAdmitClient(): String? {
        val clientId = UUID.randomUUID().toString()
        stateful.update { admitClientState(this, clientId) }
        return if (clientId in state.value.activeClients) clientId else null
    }

    private fun admitClientState(current: DeviceSocketServerState, clientId: String): DeviceSocketServerState =
        if (current.activeClients.size >= 32) current
        else current.copy(activeClients = current.activeClients + clientId)

    private fun launchClientSession(clientId: String, socket: LocalSocket) {
        scope.launch { runClientSession(clientId, socket) }
    }

    private suspend fun runClientSession(clientId: String, socket: LocalSocket) {
        try {
            serve(socket)
        } finally {
            stateful.update { copy(activeClients = activeClients - clientId) }
            closeSocket(socket)
        }
    }

    private suspend fun serve(socket: LocalSocket) {
        if (socket.peerCredentials.uid != Process.myUid()) return
        serveAuthorizedClient(socket)
    }

    private suspend fun serveAuthorizedClient(socket: LocalSocket) {
        var id = ""
        try {
            val request = readAndDecodeRequest(socket) ?: return
            id = request.id
            executeAuthorizedRequest(socket, request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            writeResponse(socket, encodeDeviceResponse(id, Result.Failure(DeviceError("invalid_request", invalidRequestMessage(error)))))
        }
    }

    private suspend fun readAndDecodeRequest(socket: LocalSocket): IncomingDeviceRequest? {
        socket.soTimeout = 5_000
        val cancelHook = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) closeSocket(socket)
        }
        val source = try {
            readRequest(socket.inputStream).getOrElse {
                writeResponse(socket, encodeDeviceResponse("", Result.Failure(it)))
                return null
            }
        } finally {
            cancelHook?.dispose()
        }
        return decodeDeviceRequest(source, deferAuthorizedErrors = true).getOrElse { wire ->
            writeResponse(socket, encodeDeviceResponse(wire.id, Result.Failure(wire.error)))
            return null
        }
    }

    private suspend fun executeAuthorizedRequest(socket: LocalSocket, request: IncomingDeviceRequest) = coroutineScope {
        socket.soTimeout = 0
        var peerDisconnected = false
        var outcome: Result<DeviceResult, DeviceError> = Result.Failure(DeviceError("cancelled", "Device control was stopped."))
        val operation = launch {
            outcome = runDeviceCommand(request) { peerDisconnected }
        }
        val disconnected = launch(dispatchers.io) {
            try { socket.inputStream.read() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
            peerDisconnected = true
            operation.cancel()
        }
        try {
            operation.join()
            writeResponse(socket, encodeDeviceResponse(request.id, outcome))
        } finally {
            closeSocket(socket)
            disconnected.cancel()
        }
    }

    private suspend fun runDeviceCommand(
        request: IncomingDeviceRequest,
        isPeerDisconnected: () -> Boolean,
    ): Result<DeviceResult, DeviceError> = try {
        withTimeout(request.timeoutMs.milliseconds) { router.execute(request) }
    } catch (_: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        Result.Failure(DeviceError("timeout", "The device command timed out."))
    } catch (cancelled: CancellationException) {
        if (!isPeerDisconnected()) throw cancelled
        Result.Failure(DeviceError("cancelled", "Device control was stopped."))
    } catch (error: Exception) {
        Result.Failure(DeviceError("failed", commandFailureMessage(error)))
    }

    private fun commandFailureMessage(error: Exception): String =
        error.message ?: "The device command failed."

    private fun invalidRequestMessage(error: Exception): String =
        error.message ?: "Invalid request."

    private fun closeSocket(socket: LocalSocket) {
        captureResult("Could not close device socket.") { socket.close() }.handleFailure { log { it } }
    }

    private fun writeResponse(socket: LocalSocket, payload: String) =
        captureResult("Could not write device response.") {
            socket.outputStream.write((payload + "\n").toByteArray())
            socket.outputStream.flush()
        }.handleFailure { log { it } }

    private suspend fun readRequest(input: InputStream): Result<String, DeviceError> {
        val context = currentCoroutineContext()
        return runInterruptible(dispatchers.io) {
            val bytes = ByteArrayOutputStream()
            while (bytes.size() <= 65_536) {
                context.ensureActive()
                val value = input.read()
                if (value == -1) return@runInterruptible Result.Failure(DeviceError("invalid_request", "Incomplete request."))
                if (value == 10) return@runInterruptible Result.Success(bytes.toString("UTF-8"))
                bytes.write(value)
            }
            Result.Failure(DeviceError("invalid_request", "Device request is too large."))
        }
    }
}
