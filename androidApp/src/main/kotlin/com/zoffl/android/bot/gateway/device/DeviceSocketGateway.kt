package com.zoffl.android.bot.gateway.device

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.system.Os
import android.system.OsConstants
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class DeviceSocketRetentionId(val value: String)

sealed interface DeviceSocketEvent {
    data class RequestReceived(val sessionId: String, val request: IncomingDeviceRequest) : DeviceSocketEvent
    data class PeerDisconnected(val sessionId: String) : DeviceSocketEvent
}

private class ActiveClientSession(
    val socket: LocalSocket,
    val slots: Semaphore,
)

class DeviceSocketGateway(
    private val storage: AgentStorage,
    private val dispatchers: AppDispatchers,
) {
    private val mutableEvents = MutableSharedFlow<DeviceSocketEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    val events: Flow<DeviceSocketEvent> = mutableEvents.asSharedFlow()

    private val gate = Mutex()
    private val retentions = mutableSetOf<String>()
    private val activeListener = AtomicReference<LocalServerSocket?>(null)
    private val activeSessions = ConcurrentHashMap<String, ActiveClientSession>()
    private val openSockets = ConcurrentHashMap.newKeySet<LocalSocket>()
    private var serverJob: Job? = null

    suspend fun retain(): Result<DeviceSocketRetentionId, String> = withContext(dispatchers.io) {
        gate.withLock { retainLocked() }
    }

    suspend fun release(id: DeviceSocketRetentionId) = withContext(NonCancellable + dispatchers.io) {
        gate.withLock {
            retentions.remove(id.value)
            if (retentions.isEmpty()) shutdownLocked()
        }
    }

    suspend fun replyAndClose(sessionId: String, requestId: String, result: Result<DeviceResult, DeviceError>) {
        val session = activeSessions.remove(sessionId) ?: return
        try {
            writeResponse(session.socket, encodeDeviceResponse(requestId, result))
        } finally {
            closeSocket(session.socket)
            session.slots.release()
        }
    }

    private suspend fun retainLocked(): Result<DeviceSocketRetentionId, String> {
        if (activeListener.get() == null) {
            serverJob?.cancelAndJoin()
            serverJob = null
            bindLocked().handleFailure { return Result.Failure(it) }
        }
        val id = UUID.randomUUID().toString()
        retentions.add(id)
        return Result.Success(DeviceSocketRetentionId(id))
    }

    private suspend fun shutdownLocked() {
        val server = activeListener.getAndSet(null)
        val job = serverJob
        serverJob = null
        server?.let(::closeServerSocket)
        closeAllSockets()
        job?.cancelAndJoin()
        removeSocketFile()
    }

    private suspend fun closeAllSockets() {
        for (sessionId in activeSessions.keys) closeSessionAndEmitDisconnect(sessionId)
        for (socket in openSockets) closeSocket(socket)
    }

    private fun removeSocketFile() {
        val path = storage.deviceControlSocketFile()
        if (path.exists() && !path.isDirectory) path.delete()
    }

    private fun bindLocked(): Result<Unit, String> {
        val directory = prepareSocketDirectory()
            ?: return Result.Failure("Could not create the device control socket directory.")
        return try {
            Os.chmod(directory.absolutePath, 448)
            openListenerLocked()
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
            startAcceptLoopLocked(server)
            bound = true
            return Result.Success(Unit)
        } finally {
            if (!bound) cleanupUnboundSockets(server, duplicated)
        }
    }

    private fun startAcceptLoopLocked(server: LocalServerSocket) {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + dispatchers.io)
        val slots = Semaphore(32)
        serverJob = job
        activeListener.set(server)
        scope.launch {
            captureResult("Device socket accept loop failed.") {
                acceptLoop(server, scope, slots)
            }.handleFailure { log { it } }
        }
    }

    private fun bindAndDuplicateSocket(socketPath: String): FileDescriptor {
        val socket = LocalSocket()
        return try {
            socket.bind(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
            Os.dup(socket.fileDescriptor)
        } finally {
            captureResult("Could not close temporary bind socket.") { socket.close() }.handleFailure { log { it } }
        }
    }

    private fun cleanupUnboundSockets(server: LocalServerSocket?, duplicated: FileDescriptor?) {
        if (server != null) closeServerSocket(server)
        else if (duplicated != null) closeDescriptor(duplicated)
        removeSocketFile()
    }

    private fun closeDescriptor(descriptor: FileDescriptor) {
        captureResult("Could not close socket descriptor.") { Os.close(descriptor) }.handleFailure { log { it } }
    }

    private fun closeServerSocket(server: LocalServerSocket) {
        captureResult("Could not shut down server socket.") {
            server.fileDescriptor?.let { Os.shutdown(it, OsConstants.SHUT_RDWR) }
        }.handleFailure { }
        captureResult("Could not close server socket.") { server.close() }.handleFailure { log { it } }
    }

    private suspend fun acceptLoop(server: LocalServerSocket, scope: CoroutineScope, slots: Semaphore) {
        try {
            while (currentCoroutineContext().isActive) {
                val socket = acceptNextSocket(server) ?: return
                dispatchAcceptedClient(socket, scope, slots)
            }
        } finally {
            withContext(NonCancellable) {
                cleanupExitedAcceptLoop(server)
            }
        }
    }

    private fun cleanupExitedAcceptLoop(server: LocalServerSocket) {
        if (!activeListener.compareAndSet(server, null)) return
        closeServerSocket(server)
        removeSocketFileIfIdle()
    }

    private fun removeSocketFileIfIdle() {
        if (!gate.tryLock()) return
        try {
            removeSocketFileIfUnbound()
        } finally {
            gate.unlock()
        }
    }

    private fun removeSocketFileIfUnbound() {
        if (activeListener.get() == null) removeSocketFile()
    }

    private suspend fun acceptNextSocket(server: LocalServerSocket): LocalSocket? = try {
        runInterruptible(dispatchers.io) { server.accept() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        reportAcceptFailure(server, error)
        null
    }

    private fun reportAcceptFailure(server: LocalServerSocket, error: Exception) {
        if (activeListener.get() === server) {
            log(throwable = error) { acceptFailureMessage(error) }
        }
    }

    private fun acceptFailureMessage(error: Exception): String =
        error.message ?: "Device control socket stopped."

    private fun dispatchAcceptedClient(socket: LocalSocket, scope: CoroutineScope, slots: Semaphore) {
        if (!slots.tryAcquire()) {
            closeSocket(socket)
            return
        }
        openSockets.add(socket)
        scope.launch {
            captureResult("Device socket client session failed.") {
                runClientSession(socket, slots)
            }.handleFailure { log { it } }
        }
    }

    private suspend fun runClientSession(socket: LocalSocket, slots: Semaphore) {
        var sessionId: String? = null
        try {
            sessionId = startAuthorizedSession(socket, slots)
            if (sessionId != null) awaitPeerDisconnect(socket)
        } finally {
            finishClientSession(sessionId, socket, slots)
        }
    }

    private suspend fun startAuthorizedSession(socket: LocalSocket, slots: Semaphore): String? {
        if (socket.peerCredentials.uid != Process.myUid()) return null
        val request = readRequestOrReplyError(socket) ?: return null
        return registerAndEmitSession(socket, slots, request)
    }

    private suspend fun registerAndEmitSession(
        socket: LocalSocket,
        slots: Semaphore,
        request: IncomingDeviceRequest,
    ): String {
        val id = UUID.randomUUID().toString()
        socket.soTimeout = 0
        activeSessions[id] = ActiveClientSession(socket, slots)
        mutableEvents.emit(DeviceSocketEvent.RequestReceived(id, request))
        return id
    }

    private suspend fun finishClientSession(sessionId: String?, socket: LocalSocket, slots: Semaphore) {
        if (sessionId == null) {
            closeSocket(socket)
            slots.release()
        } else {
            withContext(NonCancellable) { closeSessionAndEmitDisconnect(sessionId) }
        }
    }

    private suspend fun awaitPeerDisconnect(socket: LocalSocket) {
        try {
            withCancellationAbort({ closeSocket(socket) }) {
                runInterruptible(dispatchers.io) { socket.inputStream.read() }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
        }
    }

    private suspend fun closeSessionAndEmitDisconnect(sessionId: String) {
        val session = activeSessions.remove(sessionId) ?: return
        closeSocket(session.socket)
        session.slots.release()
        mutableEvents.emit(DeviceSocketEvent.PeerDisconnected(sessionId))
    }

    private suspend fun readRequestOrReplyError(socket: LocalSocket): IncomingDeviceRequest? = try {
        decodeRequestOrReplyError(socket)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        writeResponse(socket, encodeDeviceResponse("", Result.Failure(DeviceError("invalid_request", invalidRequestMessage(error)))))
        null
    }

    private suspend fun decodeRequestOrReplyError(socket: LocalSocket): IncomingDeviceRequest? {
        socket.soTimeout = 5_000
        val context = currentCoroutineContext()
        val source = withCancellationAbort({ closeSocket(socket) }) {
            runInterruptible(dispatchers.io) { readRequestLine(context, socket.inputStream) }
        }.getOrElse {
            writeResponse(socket, encodeDeviceResponse("", Result.Failure(it)))
            return null
        }
        return decodeDeviceRequest(source, deferAuthorizedErrors = true).getOrElse { wire ->
            writeResponse(socket, encodeDeviceResponse(wire.id, Result.Failure(wire.error)))
            return null
        }
    }

    private fun invalidRequestMessage(error: Exception): String =
        error.message ?: "Invalid request."

    private fun closeSocket(socket: LocalSocket) {
        openSockets.remove(socket)
        captureResult("Could not shut down device socket.") { socket.shutdownInput() }.handleFailure { }
        captureResult("Could not close device socket.") { socket.close() }.handleFailure { log { it } }
    }

    private suspend fun writeResponse(socket: LocalSocket, payload: String) {
        captureResult("Could not write device response.") {
            withCancellationAbort({ closeSocket(socket) }) {
                runInterruptible(dispatchers.io) {
                    socket.outputStream.write((payload + "\n").toByteArray())
                    socket.outputStream.flush()
                }
            }
        }.handleFailure { log { it } }
    }

    private fun readRequestLine(context: CoroutineContext, input: InputStream): Result<String, DeviceError> {
        val bytes = ByteArrayOutputStream()
        while (bytes.size() <= 65_536) {
            context.ensureActive()
            val completed = appendByteOrFinishLine(input.read(), bytes)
            if (completed != null) return completed
        }
        return Result.Failure(DeviceError("invalid_request", "Device request is too large."))
    }

    private fun appendByteOrFinishLine(value: Int, bytes: ByteArrayOutputStream): Result<String, DeviceError>? = when (value) {
        -1 -> Result.Failure(DeviceError("invalid_request", "Incomplete request."))
        10 -> Result.Success(bytes.toString("UTF-8"))
        else -> {
            bytes.write(value)
            null
        }
    }
}
