package com.zoffl.android.bot.service.device

import android.system.Os
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.authenticateHelperApp
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.handleFailure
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONObject

class HiddenAppSocketTransport(private val ioDispatcher: CoroutineDispatcher) {
    private val writeLock = Any()
    private var output: PrintStream = System.out
    private var protocolInput: InputStream = System.`in`
    private var callback: Socket? = null
    private var reconnectListener: ServerSocket? = null
    private var reconnectSecret: String? = null

    private class ReconnectLoopState(var accepted: Boolean, var keepTrying: Boolean)

    fun openReader(): BufferedReader =
        BufferedReader(InputStreamReader(protocolInput, StandardCharsets.UTF_8))

    fun hasReconnectListener(): Boolean = reconnectListener != null

    fun openReconnectListener() {
        reconnectListener = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        reconnectSecret = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    }

    suspend fun connectCallback(args: Array<String>): Result<Unit, DeviceError> {
        val target = parseCallbackTarget(args)
            ?: return Result.Failure(DeviceError("invalid_arguments", "Invalid Android debugging callback."))
        return withContext(ioDispatcher) { openCallbackSocket(target.first, target.second) }
    }

    fun readyEvent(): JSONObject = JSONObject().put("event", "ready").apply {
        val listener = reconnectListener
        val secret = reconnectSecret
        if (listener != null && secret != null) {
            putReconnectMetadata(this, listener.localPort, secret)
        }
    }

    fun closeCallback() {
        val active = callback
        callback = null
        active?.let { sock -> captureResult("Close callback.") { sock.close() }.handleFailure { } }
    }

    fun closeReconnectListener() {
        val listener = reconnectListener
        reconnectListener = null
        if (listener != null) closeQuietly("Close reconnect listener.") { listener.close() }
    }

    suspend fun acceptReconnection(): Boolean {
        val listener = reconnectListener ?: return false
        return acceptReconnectionWithListener(listener)
    }

    fun send(message: JSONObject) {
        synchronized(writeLock) {
            if (reconnectListener != null && callback?.isClosed != false) return
            output.println(message)
            output.flush()
        }
    }

    private fun parseCallbackTarget(args: Array<String>): Pair<Int, String>? {
        if (args.size != 4) return null
        val port = args[2].toIntOrNull()
        val secret = args[3]
        if (!isValidCallbackPort(port) || !secret.matches(CALLBACK_SECRET_PATTERN)) return null
        return port!! to secret
    }

    private fun isValidCallbackPort(port: Int?): Boolean = port != null && port in 1..65535

    private suspend fun openCallbackSocket(port: Int, secret: String): Result<Unit, DeviceError> {
        val socket = Socket()
        var connected = false
        val cancelHook = registerCallbackCancelHook(socket)
        try {
            val result = connectAndAttachCallback(socket, port, secret)
            connected = result is Result.Success
            return result
        } finally {
            cancelHook?.dispose()
            if (!connected) closeQuietly("Close callback socket.") { socket.close() }
        }
    }

    private suspend fun registerCallbackCancelHook(socket: Socket) =
        currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) closeQuietly("Close callback socket.") { socket.close() }
        }

    private suspend fun connectAndAttachCallback(
        socket: Socket,
        port: Int,
        secret: String,
    ): Result<Unit, DeviceError> {
        connectCallbackSocket(socket, port).handleFailure { return Result.Failure(it) }
        socket.soTimeout = 5_000
        authenticateHelperApp(socket, secret, ioDispatcher).handleFailure {
            return Result.Failure(DeviceError("adb_failed", it))
        }
        attachCallbackSocket(socket)
        return Result.Success(Unit)
    }

    private suspend fun connectCallbackSocket(socket: Socket, port: Int): Result<Unit, DeviceError> = try {
        runInterruptible(ioDispatcher) {
            socket.connect(InetSocketAddress("127.0.0.1", port), 5_000)
        }
        Result.Success(Unit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        Result.Failure(DeviceError("adb_failed", error.message ?: "Could not connect callback socket."))
    }

    private fun attachCallbackSocket(socket: Socket) {
        socket.soTimeout = 0
        synchronized(writeLock) {
            callback = socket
            protocolInput = socket.getInputStream()
            output = PrintStream(socket.getOutputStream(), true, StandardCharsets.UTF_8.name())
        }
    }

    private fun putReconnectMetadata(event: JSONObject, port: Int, secret: String) {
        event.put("reconnectPort", port)
        event.put("reconnectSecret", secret)
        val classpath = helperClasspath()
        if (classpath.isNotEmpty()) event.put("sourceDir", classpath)
    }

    private fun helperClasspath(): String {
        val envPath = nonNullString(Os.getenv("CLASSPATH"))
        return envPath.ifEmpty { nonNullString(System.getProperty("java.class.path")) }
    }

    private fun nonNullString(value: String?): String = value ?: ""

    private suspend fun acceptReconnectionWithListener(listener: ServerSocket): Boolean {
        val secret = reconnectSecret ?: return false
        return acceptReconnectionLoop(listener, secret)
    }

    private suspend fun acceptReconnectionLoop(listener: ServerSocket, secret: String): Boolean {
        val state = ReconnectLoopState(accepted = false, keepTrying = true)
        while (shouldTryReconnect(state)) {
            acceptReconnectIteration(listener, secret, state)
        }
        return state.accepted
    }

    private suspend fun shouldTryReconnect(state: ReconnectLoopState): Boolean =
        state.keepTrying && currentCoroutineContext().isActive

    private suspend fun acceptReconnectIteration(
        listener: ServerSocket,
        secret: String,
        state: ReconnectLoopState,
    ) {
        val client = acceptReconnectClient(listener)
        if (client == null) {
            state.keepTrying = false
            return
        }
        finishReconnectAttempt(client, secret, state)
    }

    private suspend fun finishReconnectAttempt(
        client: Socket,
        secret: String,
        state: ReconnectLoopState,
    ) {
        if (authenticateReconnectClient(client, secret)) {
            state.accepted = true
            state.keepTrying = false
        }
    }

    private suspend fun acceptReconnectClient(listener: ServerSocket): Socket? = try {
        runInterruptible(ioDispatcher) { listener.accept() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun authenticateReconnectClient(client: Socket, secret: String): Boolean {
        var accepted = false
        try {
            accepted = runReconnectAuthentication(client, secret)
        } finally {
            closeRejectedReconnectSocket(client, accepted)
        }
        return accepted
    }

    private suspend fun runReconnectAuthentication(client: Socket, secret: String): Boolean = try {
        client.soTimeout = 10_000
        attachIfAuthenticated(client, authenticateHelperApp(client, secret, ioDispatcher))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun attachIfAuthenticated(client: Socket, auth: Result<*, *>): Boolean {
        if (auth !is Result.Success) return false
        attachCallbackSocket(client)
        return true
    }

    private fun closeRejectedReconnectSocket(client: Socket, accepted: Boolean) {
        if (!accepted) closeQuietly("Close rejected reconnect socket.") { client.close() }
    }

    private fun closeQuietly(label: String, action: () -> Unit) {
        captureResult(label, action).handleFailure { }
    }

    private companion object {
        val CALLBACK_SECRET_PATTERN = Regex("[0-9a-f]{64}")
    }
}
