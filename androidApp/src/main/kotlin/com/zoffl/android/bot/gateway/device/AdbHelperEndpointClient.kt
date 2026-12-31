package com.zoffl.android.bot.gateway.device

import android.content.Context
import android.util.AtomicFile
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.closeQuietly
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.writeAtomically
import io.github.muntashirakon.adb.AdbStream
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class AdbHelperEndpointClient(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher,
) {
    suspend fun launchAndHandshakeHelper(
        connecting: AdbConnectionAttempt,
        manager: AdbConnectionManager,
    ): Result<AdbSession, String> {
        var listener: ServerSocket? = null
        val bootstrap = AtomicReference<AdbStream?>(null)
        var socket: Socket? = null
        var session: AdbSession? = null
        return try {
            val server = runInterruptible(ioDispatcher) { ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).also(connecting::own) }
                .also { it.soTimeout = 15_000; listener = it }
            val secret = generateHelperSecret()
            val command = buildHelperLaunchCommand(server.localPort, secret)
            coroutineScope {
                val streamJob = launch(ioDispatcher) {
                    runInterruptible { manager.openStream(command).also(connecting::own) }.also(bootstrap::set)
                }
                val accepted = acceptHelperSocket(connecting, server).also { socket = it }
                val reader = authenticateAndAwaitReady(accepted, secret).getOrElse {
                    streamJob.cancel()
                    return@coroutineScope Result.Failure(it)
                }
                finishBootstrapStream(streamJob, bootstrap).getOrElse { return@coroutineScope Result.Failure(it) }
                session = AdbSession(accepted, reader)
                Result.Success(session)
            }
        } finally {
            releaseBootstrapResources(connecting, bootstrap.get(), listener, socket, session)
        }
    }

    private suspend fun finishBootstrapStream(
        streamJob: Job,
        bootstrap: AtomicReference<AdbStream?>,
    ): Result<Unit, String> {
        val opened = withTimeoutOrNull(1_500.milliseconds) { streamJob.join(); bootstrap.get() }
        if (opened == null) {
            streamJob.cancel()
            return Result.Success(Unit)
        }
        return signalBootstrapReadyAndDrain(opened)
    }

    private suspend fun acceptHelperSocket(
        connecting: AdbConnectionAttempt,
        listener: ServerSocket,
    ): Socket = withCancellationAbort(listener::closeQuietly) {
        runInterruptible(ioDispatcher) { listener.accept().also(connecting::own) }.also {
            it.soTimeout = 10_000
        }
    }

    private fun releaseBootstrapResources(
        connecting: AdbConnectionAttempt,
        bootstrap: AdbStream?,
        listener: ServerSocket?,
        socket: Socket?,
        session: AdbSession?,
    ) {
        releaseAndClose(connecting, bootstrap)
        releaseAndClose(connecting, listener)
        if (session == null) releaseAndClose(connecting, socket)
    }

    private fun generateHelperSecret(): String =
        ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun buildHelperLaunchCommand(localPort: Int, secret: String): String {
        val source = "'" + context.applicationInfo.sourceDir.replace("'", "'\\''") + "'"
        return "shell:CLASSPATH=$source nohup setsid app_process /system/bin com.zoffl.android.bot.handler.device.HiddenAppServer ${context.packageName} --callback $localPort $secret </dev/null >/dev/null 2>&1 & read -r -t 15 ready"
    }

    private suspend fun authenticateAndAwaitReady(socket: Socket, secret: String): Result<BufferedReader, String> =
        withCancellationAbort(socket::closeQuietly) {
            authenticateHelper(socket, secret, ioDispatcher).getOrElse { return@withCancellationAbort Result.Failure(it) }
            val reader = runInterruptible(ioDispatcher) { socket.getInputStream().bufferedReader(Charsets.UTF_8) }
            val event = readHelperReadyEvent(reader, ioDispatcher).getOrElse { return@withCancellationAbort Result.Failure(it) }
            saveHelperEndpoint(event)
            socket.soTimeout = 0
            Result.Success(reader)
        }

    private suspend fun signalBootstrapReadyAndDrain(bootstrap: AdbStream): Result<Unit, String> =
        withCancellationAbort(bootstrap::closeQuietly) {
            runInterruptible(ioDispatcher) {
                bootstrap.openOutputStream().write(10)
                readBootstrapCompletion(bootstrap)
            }
        }

    private fun readBootstrapCompletion(bootstrap: AdbStream): Result<Unit, String> = try {
        bootstrap.openInputStream().read()
        Result.Success(Unit)
    } catch (error: IOException) {
        handleBootstrapDrainError(bootstrap, error)
    }

    private fun handleBootstrapDrainError(bootstrap: AdbStream, error: IOException): Result<Unit, String> =
        if (bootstrap.isClosed) Result.Success(Unit) else Result.Failure(bootstrapErrorMessage(error))

    private fun bootstrapErrorMessage(error: IOException): String =
        error.message ?: "Could not complete Android debugging bootstrap."

    suspend fun reconnectSavedHelper(connecting: AdbConnectionAttempt, endpoint: HelperReconnectEndpoint): AdbSession? {
        val connected = connectAndHandshakeSavedEndpoint(endpoint, connectTimeoutMs = 2_000, readTimeoutMs = 10_000, owner = connecting)
        if (connected == null) {
            if (!connecting.isClosed()) clearHelperEndpoint()
            return null
        }
        return adoptReconnectedHelper(connecting, connected)
    }

    private suspend fun adoptReconnectedHelper(
        connecting: AdbConnectionAttempt,
        connected: Triple<Socket, BufferedReader, WireHelperReadyEvent>,
    ): AdbSession? {
        val [socket, reader, event] = connected
        var adopted: AdbSession? = null
        return try {
            adopted = adoptOrShutdownMismatchedHelper(socket, reader, event)
            adopted
        } finally {
            releaseSocketIfNull(adopted, connecting, socket)
        }
    }

    private suspend fun adoptOrShutdownMismatchedHelper(
        socket: Socket,
        reader: BufferedReader,
        event: WireHelperReadyEvent,
    ): AdbSession? {
        if (isHelperSourceDirMismatch(event.sourceDir)) {
            requestHelperShutdown(socket, reader)
            clearHelperEndpoint()
            return null
        }
        socket.soTimeout = 0
        return AdbSession(socket, reader)
    }

    private fun isHelperSourceDirMismatch(sourceDir: String?): Boolean =
        sourceDir != null && isNonNullSourceDirMismatch(sourceDir)

    private fun isNonNullSourceDirMismatch(readySourceDir: String): Boolean =
        readySourceDir.isNotEmpty() && differsFromCurrentSourceDir(readySourceDir)

    private fun differsFromCurrentSourceDir(readySourceDir: String): Boolean {
        val expectedSourceDir = currentSourceDir()
        return expectedSourceDir.isNotEmpty() && readySourceDir != expectedSourceDir
    }

    private fun releaseSocketIfNull(value: Any?, owner: AdbConnectionAttempt?, socket: Socket) {
        if (value == null) releaseAndClose(owner, socket)
    }

    private fun releaseAndClose(owner: AdbConnectionAttempt?, resource: Closeable?) {
        if (resource == null) return
        owner?.release(resource)
        resource.closeQuietly()
    }

    suspend fun shutdownSavedHelper(endpoint: HelperReconnectEndpoint) {
        val connected = connectAndHandshakeSavedEndpoint(endpoint, connectTimeoutMs = 1_000, readTimeoutMs = 1_500, owner = null) ?: return
        try {
            requestHelperShutdown(connected.first, connected.second)
        } finally {
            captureResult({}) { connected.first.close() }.handleFailure { }
        }
    }

    private suspend fun connectAndHandshakeSavedEndpoint(
        endpoint: HelperReconnectEndpoint,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        owner: AdbConnectionAttempt?,
    ): Triple<Socket, BufferedReader, WireHelperReadyEvent>? {
        val socket = Socket()
        var result: Triple<Socket, BufferedReader, WireHelperReadyEvent>? = null
        return try {
            result = tryHandshakeSavedEndpoint(socket, endpoint, connectTimeoutMs, readTimeoutMs, owner)
            result
        } finally {
            releaseSocketIfNull(result, owner, socket)
        }
    }

    private suspend fun tryHandshakeSavedEndpoint(
        socket: Socket,
        endpoint: HelperReconnectEndpoint,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        owner: AdbConnectionAttempt?,
    ): Triple<Socket, BufferedReader, WireHelperReadyEvent>? = try {
        handshakeSavedEndpoint(socket, endpoint, connectTimeoutMs, readTimeoutMs, owner)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    private suspend fun handshakeSavedEndpoint(
        socket: Socket,
        endpoint: HelperReconnectEndpoint,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        owner: AdbConnectionAttempt?,
    ): Triple<Socket, BufferedReader, WireHelperReadyEvent>? = withCancellationAbort(socket::closeQuietly) {
        owner?.own(socket)
        runInterruptible(ioDispatcher) { socket.connect(InetSocketAddress("127.0.0.1", endpoint.port), connectTimeoutMs) }
        socket.soTimeout = readTimeoutMs
        if (authenticateHelper(socket, endpoint.secret, ioDispatcher) is Result.Failure) return@withCancellationAbort null
        awaitSavedEndpointReady(socket)
    }

    private suspend fun awaitSavedEndpointReady(
        socket: Socket,
    ): Triple<Socket, BufferedReader, WireHelperReadyEvent>? {
        val reader = runInterruptible(ioDispatcher) { socket.getInputStream().bufferedReader(Charsets.UTF_8) }
        val event = readHelperReadyEvent(reader, ioDispatcher).getOrElse { return null }
        return Triple(socket, reader, event)
    }

    private suspend fun requestHelperShutdown(socket: Socket, reader: BufferedReader) {
        try {
            withCancellationAbort(socket::closeQuietly) {
                sendShutdownFrame(socket)
                readBoundedLine(reader, 1_048_576, DeviceError("adb_failed", "Android debugging response is too large."), ioDispatcher, socket)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
        }
    }

    private suspend fun sendShutdownFrame(socket: Socket) {
        socket.soTimeout = 1_500
        val frame = appJson.encodeToString(
            WireAdbRequest.serializer(WireEmptyAdbArgs.serializer()),
            WireAdbRequest(UUID.randomUUID().toString(), "", "shutdown", WireEmptyAdbArgs()),
        ).toByteArray(Charsets.UTF_8)
        runInterruptible(ioDispatcher) {
            val out = socket.getOutputStream()
            out.write(frame)
            out.write('\n'.code)
            out.flush()
        }
    }

    private fun helperEndpointFile(): File? = captureResult({}) {
        context.noBackupFilesDir?.let { File(it, "adb-helper-endpoint.json") }
    }.getOrElse { null }

    private fun currentSourceDir(): String = captureResult({}) {
        context.applicationInfo?.sourceDir ?: ""
    }.getOrElse { "" }

    suspend fun readHelperEndpoint(): HelperReconnectEndpoint? = withContext(ioDispatcher) {
        val file = helperEndpointFile() ?: return@withContext null
        captureResult({}) { decodeHelperEndpointFile(file) }.getOrElse { null }
    }

    private fun decodeHelperEndpointFile(file: File): HelperReconnectEndpoint? {
        val atomic = AtomicFile(file)
        if (!atomic.baseFile.exists()) return null
        val text = atomic.openRead().use { it.readBytes().toString(Charsets.UTF_8) }
        return appJson.decodeFromString<HelperReconnectEndpoint>(text)
            .takeIf { isValidReconnectEndpoint(it.port, it.secret) }
    }

    private fun isValidReconnectEndpoint(port: Int, secret: String): Boolean =
        port in 1..65535 && secret.length == 64

    private fun extractReconnectEndpoint(event: WireHelperReadyEvent): HelperReconnectEndpoint? {
        val port = event.reconnectPort ?: return null
        val secret = event.reconnectSecret ?: return null
        if (!isValidReconnectEndpoint(port, secret)) return null
        return HelperReconnectEndpoint(port, secret)
    }

    private suspend fun saveHelperEndpoint(event: WireHelperReadyEvent) = withContext(ioDispatcher) {
        val endpoint = extractReconnectEndpoint(event) ?: return@withContext
        val file = helperEndpointFile() ?: return@withContext
        val payload = appJson.encodeToString(endpoint).toByteArray(Charsets.UTF_8)
        AtomicFile(file).writeAtomically({ it.message ?: "Could not save helper endpoint." }) { output ->
            output.write(payload)
        }.handleFailure { }
    }

    suspend fun clearHelperEndpoint() = withContext(ioDispatcher) {
        val file = helperEndpointFile() ?: return@withContext
        captureResult({}) { AtomicFile(file).delete() }.handleFailure { }
    }
}
