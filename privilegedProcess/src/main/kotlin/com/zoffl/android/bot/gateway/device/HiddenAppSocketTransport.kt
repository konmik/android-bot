package com.zoffl.android.bot.gateway.device

import android.system.Os
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.closeQuietly
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.runQuietly
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.PrintStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class HiddenAppSocketTransport(private val dispatchers: AppDispatchers) {
    private class ActiveConnection(
        val socket: Socket?,
        val reader: BufferedReader,
        val output: PrintStream,
        val frames: Channel<String>,
        val writerScope: CoroutineScope,
        val writerJob: Job,
    )

    private class ReconnectEndpoint(
        val listener: ServerSocket,
        val secret: String,
    )

    private sealed interface LineOutcome {
        data object Eof : LineOutcome
        data object Oversized : LineOutcome
        data class Text(val value: String) : LineOutcome
    }

    private val lifecycleMutex = Mutex()
    private val activeConnection = AtomicReference<ActiveConnection?>(null)
    private val reconnectEndpoint = AtomicReference<ReconnectEndpoint?>(null)

    suspend fun openStdio() {
        val created = createConnection(null, System.`in`, System.out)
        val previous = lifecycleMutex.withLock { activeConnection.getAndSet(created) }
        if (previous != null) teardownConnection(previous)
    }

    suspend fun connectCallback(port: Int, secret: String): Result<Unit, DeviceError> {
        if (!isValidCallbackTarget(port, secret)) {
            return Result.Failure(DeviceError("invalid_arguments", "Invalid Android debugging callback."))
        }
        return withContext(dispatchers.io) { openCallbackSocket(port, secret) }
    }

    suspend fun openReconnectListener(): Result<Unit, DeviceError> = withContext(dispatchers.io) {
        lifecycleMutex.withLock {
            replaceReconnectListener()
        }
    }

    private fun replaceReconnectListener(): Result<Unit, DeviceError> = try {
        val created = ReconnectEndpoint(ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")), generateSecret())
        closePreviousReconnectEndpoint(reconnectEndpoint.getAndSet(created))
        Result.Success(Unit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.Failure(DeviceError("adb_failed", reconnectOpenErrorMessage(error)))
    }

    private fun closePreviousReconnectEndpoint(previous: ReconnectEndpoint?) {
        val endpoint = previous ?: return
        endpoint.listener.closeQuietly()
    }

    private fun reconnectOpenErrorMessage(error: Exception): String =
        error.message ?: "Could not open reconnect listener."

    fun hasReconnectListener(): Boolean = reconnectEndpoint.get() != null

    suspend fun acceptReconnection(): Result<Boolean, DeviceError> {
        val endpoint = reconnectEndpoint.get() ?: return Result.Success(false)
        return acceptReconnectionLoop(endpoint.listener, endpoint.secret)
    }

    suspend fun readRequest(): Result<HiddenProtocolRequest?, DeviceError> {
        val connection = activeConnection.get() ?: return Result.Success(null)
        while (true) {
            currentCoroutineContext().ensureActive()
            val outcome = readNextLine(connection).getOrElse { return Result.Failure(it) }
            if (outcome is LineOutcome.Eof) return Result.Success(null)
            if (outcome is LineOutcome.Oversized) continue
            val parsed = parseProtocolRequest((outcome as LineOutcome.Text).value)
            if (parsed != null) return Result.Success(parsed)
        }
    }

    suspend fun sendEvent(event: HiddenProtocolEvent) {
        enqueueFrame(encodeProtocolEvent(event))
    }

    suspend fun sendReply(reply: HiddenProtocolReply) {
        enqueueFrame(encodeProtocolReply(reply))
    }

    suspend fun sendReady() {
        val endpoint = reconnectEndpoint.get()
        val frame = encodeReadyEvent(endpoint?.listener?.localPort, endpoint?.secret, helperClasspath())
        enqueueFrame(frame)
    }

    suspend fun closeActiveConnection() {
        val connection = lifecycleMutex.withLock { activeConnection.getAndSet(null) } ?: return
        teardownConnection(connection)
    }

    suspend fun closeReconnectListener() {
        val endpoint = lifecycleMutex.withLock { reconnectEndpoint.getAndSet(null) } ?: return
        withContext(NonCancellable + dispatchers.io) { endpoint.listener.closeQuietly() }
    }

    private suspend fun enqueueFrame(frame: String) {
        val connection = activeConnection.get() ?: return
        captureResult("Enqueue frame.") { connection.frames.send(frame) }.handleFailure { }
    }

    private fun createConnection(socket: Socket?, input: InputStream, output: PrintStream): ActiveConnection {
        val reader = BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8))
        val frames = Channel<String>(WRITER_CHANNEL_CAPACITY)
        val writerScope = CoroutineScope(SupervisorJob() + dispatchers.io)
        val writerJob = writerScope.launch { writeFrames(frames, output) }
        return ActiveConnection(socket, reader, output, frames, writerScope, writerJob)
    }

    private suspend fun writeFrames(frames: Channel<String>, output: PrintStream) {
        try {
            for (frame in frames) {
                output.println(frame)
                output.flush()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    private suspend fun attachSocket(socket: Socket) {
        val created = withContext(dispatchers.io) { createSocketConnection(socket) }
        val previous = lifecycleMutex.withLock { activeConnection.getAndSet(created) }
        if (previous != null) teardownConnection(previous)
    }

    private fun createSocketConnection(socket: Socket): ActiveConnection {
        socket.soTimeout = 0
        return createConnection(
            socket = socket,
            input = socket.getInputStream(),
            output = PrintStream(socket.getOutputStream(), true, StandardCharsets.UTF_8.name()),
        )
    }

    private suspend fun teardownConnection(connection: ActiveConnection) {
        withContext(NonCancellable) {
            connection.frames.close()
            withTimeoutOrNull(1_500.milliseconds) { connection.writerJob.join() }
            connection.writerScope.cancel()
            withContext(dispatchers.io) { closeConnectionIo(connection) }
        }
    }

    private fun closeConnectionIo(connection: ActiveConnection) {
        val socket = connection.socket
        if (socket != null) socket.closeQuietly() else runQuietly(connection.output::flush)
    }

    private suspend fun readNextLine(connection: ActiveConnection): Result<LineOutcome, DeviceError> = try {
        val line = readBoundedLine(connection.reader, MAX_LINE_CHARS, OVERFLOW_ERROR, dispatchers.io, connection.socket)
        Result.Success(classifyLine(line))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        Result.Failure(DeviceError("adb_failed", error.message ?: "Hidden protocol failed."))
    }

    private fun classifyLine(line: Result<String?, DeviceError>): LineOutcome = when (line) {
        is Result.Failure -> LineOutcome.Oversized
        is Result.Success -> line.value?.let(LineOutcome::Text) ?: LineOutcome.Eof
    }

    private fun isValidCallbackTarget(port: Int, secret: String): Boolean =
        port in 1..65535 && secret.matches(CALLBACK_SECRET_PATTERN)

    private suspend fun openCallbackSocket(port: Int, secret: String): Result<Unit, DeviceError> {
        val socket = Socket()
        var connected = false
        return try {
            withCancellationAbort(socket::closeQuietly) {
                val result = connectAndAttachCallback(socket, port, secret)
                connected = result is Result.Success
                result
            }
        } finally {
            if (!connected) socket.closeQuietly()
        }
    }

    private suspend fun connectAndAttachCallback(
        socket: Socket,
        port: Int,
        secret: String,
    ): Result<Unit, DeviceError> {
        connectCallbackSocket(socket, port).handleFailure { return Result.Failure(it) }
        socket.soTimeout = 5_000
        authenticateAppAsHelper(socket, secret, dispatchers.io).handleFailure {
            return Result.Failure(DeviceError("adb_failed", it))
        }
        currentCoroutineContext().ensureActive()
        attachSocket(socket)
        return Result.Success(Unit)
    }

    private suspend fun connectCallbackSocket(socket: Socket, port: Int): Result<Unit, DeviceError> = try {
        runInterruptible(dispatchers.io) {
            socket.connect(InetSocketAddress("127.0.0.1", port), 5_000)
        }
        Result.Success(Unit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        Result.Failure(DeviceError("adb_failed", error.message ?: "Could not connect callback socket."))
    }

    private suspend fun acceptReconnectionLoop(
        listener: ServerSocket,
        secret: String,
    ): Result<Boolean, DeviceError> {
        while (currentCoroutineContext().isActive) {
            val client = acceptReconnectClient(listener) ?: return Result.Success(false)
            if (authenticateReconnectClient(client, secret)) return Result.Success(true)
        }
        currentCoroutineContext().ensureActive()
        return Result.Success(false)
    }

    private suspend fun acceptReconnectClient(listener: ServerSocket): Socket? =
        withCancellationAbort(listener::closeQuietly) {
            try {
                val socket = runInterruptible(dispatchers.io) { listener.accept() }
                if (!currentCoroutineContext().isActive) {
                    socket.closeQuietly()
                    currentCoroutineContext().ensureActive()
                }
                socket
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                null
            }
        }

    private suspend fun authenticateReconnectClient(client: Socket, secret: String): Boolean {
        var accepted = false
        return try {
            withCancellationAbort(client::closeQuietly) {
                accepted = runReconnectAuthentication(client, secret)
                accepted
            }
        } finally {
            if (!accepted) client.closeQuietly()
        }
    }

    private suspend fun runReconnectAuthentication(client: Socket, secret: String): Boolean = try {
        client.soTimeout = 10_000
        val auth = authenticateAppAsHelper(client, secret, dispatchers.io)
        currentCoroutineContext().ensureActive()
        if (auth is Result.Success) {
            attachSocket(client)
            true
        } else {
            false
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        false
    }

    private fun generateSecret(): String =
        ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun helperClasspath(): String {
        val envPath = captureResult("Read CLASSPATH.") { Os.getenv("CLASSPATH") }.getOrElse { null } ?: ""
        return envPath.ifEmpty { System.getProperty("java.class.path") ?: "" }
    }

    private companion object {
        const val MAX_LINE_CHARS = 1_048_576
        const val WRITER_CHANNEL_CAPACITY = 128
        val CALLBACK_SECRET_PATTERN = Regex("[0-9a-f]{64}")
        val OVERFLOW_ERROR = DeviceError("invalid_arguments", "Hidden request is too large.")
    }
}
