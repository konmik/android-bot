package com.zoffl.android.bot.gateway.device

import android.content.Context
import android.util.AtomicFile
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.writeAtomically
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runInterruptible

class AdbHelperEndpointClient(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher,
) {
    suspend fun launchAndHandshakeHelper(
        connecting: AdbConnectionAttempt,
        manager: AdbConnectionManager,
    ): Result<AdbSession, String> {
        val listener = runInterruptible(ioDispatcher) { ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).also(connecting::own) }
        listener.soTimeout = 15_000
        val secret = generateHelperSecret()
        val command = buildHelperLaunchCommand(listener.localPort, secret)
        val bootstrap = runInterruptible(ioDispatcher) { manager.openStream(command).also(connecting::own) }
        val socket = runInterruptible(ioDispatcher) { listener.accept().also(connecting::own) }
        socket.soTimeout = 10_000
        val reader = authenticateAndAwaitReady(socket, secret).getOrElse { return Result.Failure(it) }
        runInterruptible {
            bootstrap.openOutputStream().write(10)
            readBootstrapCompletion({ bootstrap.isClosed }) { bootstrap.openInputStream().read() }
        }.getOrElse { return Result.Failure(it) }
        runInterruptible(ioDispatcher) {
            bootstrap.close()
            listener.close()
        }
        return Result.Success(AdbSession(socket, reader))
    }

    private fun generateHelperSecret(): String =
        ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun buildHelperLaunchCommand(localPort: Int, secret: String): String {
        val source = "'" + context.applicationInfo.sourceDir.replace("'", "'\\''") + "'"
        return "shell:CLASSPATH=$source nohup setsid app_process /system/bin com.zoffl.android.bot.service.device.HiddenAppServer ${context.packageName} --callback $localPort $secret </dev/null >/dev/null 2>&1 & read -r ready"
    }

    private suspend fun authenticateAndAwaitReady(socket: Socket, secret: String): Result<BufferedReader, String> {
        authenticateHelper(socket, secret, ioDispatcher).getOrElse { return Result.Failure(it) }
        val reader = runInterruptible(ioDispatcher) { socket.getInputStream().bufferedReader(Charsets.UTF_8) }
        val event = readHelperReadyEvent(reader, ioDispatcher).getOrElse { return Result.Failure(it) }
        saveHelperEndpoint(event)
        socket.soTimeout = 0
        return Result.Success(reader)
    }

    private fun readBootstrapCompletion(isClosed: () -> Boolean, drain: () -> Unit): Result<Unit, String> = try {
        drain()
        Result.Success(Unit)
    } catch (error: IOException) {
        handleBootstrapDrainError(isClosed, error)
    }

    private fun handleBootstrapDrainError(isClosed: () -> Boolean, error: IOException): Result<Unit, String> =
        if (isClosed()) Result.Success(Unit) else Result.Failure(bootstrapErrorMessage(error))

    private fun bootstrapErrorMessage(error: IOException): String =
        error.message ?: "Could not complete Android debugging bootstrap."

    suspend fun reconnectSavedHelper(connecting: AdbConnectionAttempt, endpoint: HelperReconnectEndpoint): AdbSession? {
        val connected = connectSavedEndpoint(endpoint, connectTimeoutMs = 2_000, readTimeoutMs = 10_000, owner = connecting)
        if (connected == null) {
            clearHelperEndpointIfOpen(connecting)
            return null
        }
        return adoptReconnectedHelper(connecting, connected)
    }

    private fun clearHelperEndpointIfOpen(connecting: AdbConnectionAttempt) {
        if (!connecting.isClosed()) clearHelperEndpoint()
    }

    private suspend fun adoptReconnectedHelper(
        connecting: AdbConnectionAttempt,
        connected: Triple<Socket, BufferedReader, WireHelperReadyEvent>,
    ): AdbSession? {
        val [socket, reader, event] = connected
        var adopted: AdbSession? = null
        return try {
            adopted = verifyAndAdoptReconnectedHelper(socket, reader, event)
            adopted
        } finally {
            releaseSocketIfNull(adopted, connecting, socket)
        }
    }

    private suspend fun verifyAndAdoptReconnectedHelper(
        socket: Socket,
        reader: BufferedReader,
        event: WireHelperReadyEvent,
    ): AdbSession? {
        if (isHelperSourceDirMismatch(event.sourceDir)) {
            shutdownMismatchedHelper(socket, reader)
            return null
        }
        socket.soTimeout = 0
        return AdbSession(socket, reader)
    }

    private suspend fun shutdownMismatchedHelper(socket: Socket, reader: BufferedReader) {
        requestHelperShutdown(socket, reader)
        clearHelperEndpoint()
    }

    private fun isHelperSourceDirMismatch(sourceDir: String?): Boolean =
        sourceDir != null && isNonNullSourceDirMismatch(sourceDir)

    private fun isNonNullSourceDirMismatch(readySourceDir: String): Boolean =
        readySourceDir.isNotEmpty() && differsFromCurrentSourceDir(readySourceDir)

    private fun differsFromCurrentSourceDir(readySourceDir: String): Boolean {
        val expectedSourceDir = currentSourceDir()
        return expectedSourceDir.isNotEmpty() && isDifferentString(readySourceDir, expectedSourceDir)
    }

    private fun isDifferentString(first: String, second: String): Boolean = first != second

    private fun releaseSocketIfNull(value: Any?, owner: AdbConnectionAttempt?, socket: Socket) {
        if (value == null) releaseAndCloseSocket(owner, socket)
    }

    private fun releaseAndCloseSocket(owner: AdbConnectionAttempt?, socket: Socket) {
        owner?.release(socket)
        captureResult({}) { socket.close() }.handleFailure { }
    }

    suspend fun shutdownSavedHelper(endpoint: HelperReconnectEndpoint) {
        val connected = connectSavedEndpoint(endpoint, connectTimeoutMs = 1_000, readTimeoutMs = 1_500, owner = null) ?: return
        try {
            requestHelperShutdown(connected.first, connected.second)
        } finally {
            captureResult({}) { connected.first.close() }.handleFailure { }
        }
    }

    private suspend fun connectSavedEndpoint(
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
        null
    }

    private suspend fun handshakeSavedEndpoint(
        socket: Socket,
        endpoint: HelperReconnectEndpoint,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        owner: AdbConnectionAttempt?,
    ): Triple<Socket, BufferedReader, WireHelperReadyEvent>? {
        ownSocketIfPresent(owner, socket)
        runInterruptible { socket.connect(InetSocketAddress("127.0.0.1", endpoint.port), connectTimeoutMs) }
        socket.soTimeout = readTimeoutMs
        if (authenticateHelper(socket, endpoint.secret, ioDispatcher) is Result.Failure) return null
        return awaitSavedEndpointReady(socket)
    }

    private fun ownSocketIfPresent(owner: AdbConnectionAttempt?, socket: Socket) {
        owner?.own(socket)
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
            socket.soTimeout = 1_500
            val frame = appJson.encodeToString(
                WireAdbRequest.serializer(WireEmptyAdbArgs.serializer()),
                WireAdbRequest(UUID.randomUUID().toString(), "", "shutdown", WireEmptyAdbArgs()),
            ).toByteArray(Charsets.UTF_8)
            runInterruptible {
                val out = socket.getOutputStream()
                out.write(frame)
                out.write('\n'.code)
                out.flush()
            }
            readBoundedLine(reader, 1_048_576, DeviceError("adb_failed", "Android debugging response is too large."), ioDispatcher)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    private fun helperEndpointFile(): File? = captureResult({}) {
        context.noBackupFilesDir?.let { File(it, "adb-helper-endpoint.json") }
    }.getOrElse { null }

    private fun currentSourceDir(): String = captureResult({}) {
        readApplicationSourceDir()
    }.getOrElse { "" }

    private fun readApplicationSourceDir(): String {
        val info = context.applicationInfo ?: return ""
        return nonNullSourceDir(info.sourceDir)
    }

    private fun nonNullSourceDir(sourceDir: String?): String = sourceDir ?: ""

    fun readHelperEndpoint(): HelperReconnectEndpoint? {
        val file = helperEndpointFile() ?: return null
        return captureResult({}) { decodeHelperEndpointFile(file) }.getOrElse { null }
    }

    private fun decodeHelperEndpointFile(file: File): HelperReconnectEndpoint? {
        val atomic = AtomicFile(file)
        if (!atomic.baseFile.exists()) return null
        val text = atomic.openRead().use { it.readBytes().toString(Charsets.UTF_8) }
        return validatedHelperEndpoint(appJson.decodeFromString<HelperReconnectEndpoint>(text))
    }

    private fun validatedHelperEndpoint(endpoint: HelperReconnectEndpoint): HelperReconnectEndpoint? =
        if (isValidReconnectEndpoint(endpoint.port, endpoint.secret)) endpoint else null

    private fun isValidReconnectEndpoint(port: Int, secret: String): Boolean =
        port in 1..65535 && secret.length == 64

    private fun extractReconnectEndpoint(event: WireHelperReadyEvent): HelperReconnectEndpoint? {
        val port = event.reconnectPort ?: return null
        val secret = event.reconnectSecret ?: return null
        if (!isValidReconnectEndpoint(port, secret)) return null
        return HelperReconnectEndpoint(port, secret)
    }

    private fun saveHelperEndpoint(event: WireHelperReadyEvent) {
        val endpoint = extractReconnectEndpoint(event) ?: return
        val file = helperEndpointFile() ?: return
        val payload = appJson.encodeToString(endpoint).toByteArray(Charsets.UTF_8)
        AtomicFile(file).writeAtomically({ it.message ?: "Could not save helper endpoint." }) { output ->
            output.write(payload)
        }.handleFailure { }
    }

    fun clearHelperEndpoint() {
        val file = helperEndpointFile() ?: return
        captureResult({}) { AtomicFile(file).delete() }.handleFailure { }
    }
}
