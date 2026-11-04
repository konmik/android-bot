package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.util.primitive
import android.content.Context
import android.util.Log
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import androidx.core.net.toUri
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import android.os.Bundle
import com.zoffl.mybot.device.HiddenAppServer
import com.zoffl.mybot.gateway.device.AdbIdentityStore
import com.zoffl.mybot.gateway.device.AdbInputLeases
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.decodeAdbReply
import com.zoffl.mybot.gateway.device.readBoundedLine
import com.zoffl.mybot.gateway.device.authenticateHelper

class AdbTargetEvents(
    private val takenOver: (String, Long, Long) -> Unit,
    private val disconnected: (Long) -> Unit,
) {
    fun takenOver(owner: String, connectionGeneration: Long, targetGeneration: Long) =
        takenOver.invoke(owner, connectionGeneration, targetGeneration)
    fun disconnected(generation: Long) = disconnected.invoke(generation)
}

data class AdbConnectionState(val connected: Boolean = false, val generation: Long = 0)

class AdbConnection(private val inputLeases: AdbInputLeases, private val ioDispatcher: CoroutineDispatcher) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val writeLock = Mutex()
    private val transportLock = Any()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Result<JsonObject, DeviceError>>>()
    private val mutableState = MutableStateFlow(AdbConnectionState())
    val state = mutableState.asStateFlow()
    @Volatile private var context: Context? = null
    private data class HelperChannel(val socket: Socket, val generation: Long)
    @Volatile private var attempt: Attempt? = null
    @Volatile private var stream: HelperChannel? = null
    @Volatile private var targetEvents: AdbTargetEvents? = null
    private var identity: AdbIdentityStore? = null
    private fun identityStore(): Result<AdbIdentityStore, String> {
        val app = requireContext().getOrElse { return Result.Failure(it) }
        return Result.Success(identity ?: AdbIdentityStore(app).also { identity = it })
    }
    @Volatile private var onReconnect: (() -> Unit)? = null

    fun registerTargetEvents(events: AdbTargetEvents) { targetEvents = events }

    fun registerReconnect(callback: () -> Unit) { onReconnect = callback }

    @Synchronized
    fun initialize(context: Context) {
        this.context = context.applicationContext
    }

    suspend fun connect(port: Int, currentSetup: () -> Boolean): Result<Unit, String> {
        if (port !in 1..65535) return Result.Failure("Enter a valid connection port.")
        val app = requireContext().getOrElse { return Result.Failure(it) }
        val keys = identityStore().getOrElse { return Result.Failure(it) }.load().getOrElse { return Result.Failure(it) }
        disconnectTransport(false)
        val generation = state.value.generation
        var started = false
        try {
            val result = withContext(ioDispatcher) {
                val active = Attempt(Manager(keys))
                synchronized(transportLock) {
                    if (!currentSetup() || generation != state.value.generation) {
                        active.close()
                        return@withContext Result.Failure("The Android debugging helper stopped.")
                    }
                    attempt = active
                }
                withTimeout(30.seconds) {
                    val connected = startupIo(active) { active.client.connect("127.0.0.1", port) }.getOrElse { return@withTimeout Result.Failure(it) }
                    if (!connected) return@withTimeout Result.Failure("Android debugging connection failed.")
                    val path = app.applicationInfo.sourceDir
                    val quoted = "'" + path.replace("'", "'\\''") + "'"
                    val packageName = app.packageName
                    val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
                    val command = "shell,v2,raw:CLASSPATH=$quoted exec /system/bin/nohup /system/bin/setsid /system/bin/app_process /system/bin com.zoffl.mybot.device.HiddenAppServer $packageName --callback ${active.listener.localPort} $secret </dev/null >/dev/null 2>&1"
                    startupIo(active) { active.launch(active.client.openStream(command)) }.handleFailure { return@withTimeout Result.Failure(it) }
                    val startupContext = currentCoroutineContext()
                    val accepted = startupIo(active) { active.accept(secret) { startupContext.ensureActive() } }.getOrElse { return@withTimeout Result.Failure(it) }
                    val socket = accepted.getOrElse { return@withTimeout Result.Failure(it) }
                    val channel = HelperChannel(socket, generation)
                    synchronized(transportLock) {
                        if (attempt !== active || !currentSetup() || generation != state.value.generation) return@withTimeout Result.Failure("The Android debugging helper stopped.")
                        stream = channel
                    }
                    val ready = CompletableDeferred<Result<Unit, String>>()
                    scope.launch { read(channel, ready) }
                    withTimeout(15.seconds) { ready.await() }.handleFailure { return@withTimeout Result.Failure(it) }
                    active.closeBootstrap()
                    synchronized(transportLock) {
                        if (!currentSetup() || stream !== channel) return@withTimeout Result.Failure("The Android debugging helper stopped.")
                        mutableState.value = mutableState.value.copy(connected = true)
                    }
                    Result.Success(Unit)
                }
            }
            started = result is Result.Success
            return result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return Result.Failure(error.message ?: "Android debugging connection failed.")
        } finally { if (!started) disconnectTransport(false, generation) }
    }

    private suspend fun <T> startupIo(active: Attempt, block: () -> T): Result<T, String> = suspendCancellableCoroutine { continuation ->
        val worker = scope.launch {
            val result = captureResult({ error -> error.message ?: "Android debugging connection failed." }) {
                runInterruptible { block() }
            }
            continuation.resume(result)
        }
        continuation.invokeOnCancellation {
            worker.cancel()
            active.close()
        }
    }

    private fun requireContext(): Result<Context, String> = context?.let { Result.Success(it) }
        ?: Result.Failure("Device control has not started.")

    fun requireConnected(): Result<Unit, DeviceError> = if (mutableState.value.connected) Result.Success(Unit)
        else Result.Failure(DeviceError("adb_disconnected", "Connect ADB in Settings to control the phone."))

    suspend fun rpc(owner: String, operation: String, args: JsonObject = buildJsonObject {}): Result<JsonObject, DeviceError> {
        val id = UUID.randomUUID().toString()
        val result = CompletableDeferred<Result<JsonObject, DeviceError>>()
        val channel = synchronized(transportLock) {
            requireConnected().handleFailure { return Result.Failure(it) }
            stream!!.also { pending[id] = result }
        }
        try {
            withTimeout(12.seconds) {
                writeLock.withLock {
                    if (synchronized(transportLock) { stream !== channel }) return@withTimeout Result.Failure(DeviceError("adb_disconnected", "Android debugging disconnected."))
                    val data = buildJsonObject {
                        put("id", id)
                        put("owner", owner)
                        put("operation", operation)
                        put("args", args)
                    }.toString().toByteArray()
                    try {
                        if (data.size > 1_000_000) return@withTimeout Result.Failure(DeviceError("invalid_arguments", "The hidden intent is too large."))
                        withContext(ioDispatcher) {
                            channel.socket.getOutputStream().apply { write(data); write(10); flush() }
                        }
                    } finally { if (operation == "unlock-screen") data.fill(0) }
                }
                return@withTimeout result.await()
            }.let { return it }
        } catch (error: CancellationException) {
            if (operation == "unlock-screen") {
                withContext(NonCancellable + ioDispatcher) {
                    withTimeoutOrNull(500.milliseconds) {
                        writeLock.withLock {
                            captureResult({ failure -> DeviceError("adb_disconnected", failure.message ?: "Android debugging disconnected.") }) {
                                if (synchronized(transportLock) { stream === channel }) channel.socket.getOutputStream().apply {
                                    write((buildJsonObject { put("id", UUID.randomUUID().toString()); put("operation", "cancel-unlock"); put("attempt", id) }.toString() + "\n").toByteArray())
                                    flush()
                                }
                            }.handleFailure { Log.w("AdbConnection", "${it.code}: ${it.message}") }
                        }
                    }
                }
            }
            if (operation !in setOf("capture", "display", "ping", "bind-owner")) {
                withContext(NonCancellable + ioDispatcher) {
                    synchronized(transportLock) { if (stream === channel) disconnectTransport() }
                }
            }
            throw error
        } catch (error: Exception) {
            return Result.Failure(DeviceError("adb_disconnected", error.message ?: "Android debugging disconnected."))
        } finally {
            pending.remove(id)
        }
    }

    private fun read(channel: HelperChannel, ready: CompletableDeferred<Result<Unit, String>>) {
        try {
            val input = BufferedReader(InputStreamReader(channel.socket.getInputStream()))
            while (true) {
                val line = readBoundedLine(input, 16_777_216, DeviceError("failed", "The hidden helper response is too large.")).getOrElse { ready.complete(Result.Failure(it.message)); return } ?: break
                if (!line.startsWith("{")) continue
                val decoded = captureResult({ error -> DeviceError("failed", error.message ?: "Invalid hidden response.") }) { Json.parseToJsonElement(line).jsonObject }
                val value = decoded.getOrElse { continue }
                when (value.primitive("event")?.contentOrNull) {
                    "ready" -> ready.complete(Result.Success(Unit))
                    "failed" -> ready.complete(Result.Failure(value.primitive("message")?.contentOrNull ?: "The Android debugging helper stopped."))
                    "takeover" -> {
                        val owner = value.primitive("owner")?.contentOrNull ?: continue
                        val targetGeneration = (value["generation"] as? JsonPrimitive)?.longOrNull ?: continue
                        synchronized(transportLock) {
                            if (stream === channel) targetEvents?.takenOver(owner, channel.generation, targetGeneration)
                        }
                    }
                }
                val id = value.primitive("id")?.contentOrNull ?: continue
                val promise = pending[id] ?: continue
                promise.complete(decodeAdbReply(value))
            }
        } catch (error: Exception) {
            ready.complete(Result.Failure(error.message ?: "The Android debugging helper stopped."))
        } finally {
            ready.complete(Result.Failure("The Android debugging helper stopped."))
            synchronized(transportLock) { if (stream === channel) disconnectTransport() }
        }
    }

    fun disconnectTransport(reconnect: Boolean = true, expectedGeneration: Long? = null) = synchronized(transportLock) {
        if (expectedGeneration != null && expectedGeneration != mutableState.value.generation) return@synchronized
        val wasConnected = mutableState.value.connected
        val generation = mutableState.value.generation
        mutableState.value = mutableState.value.copy(connected = false, generation = generation + 1)
        targetEvents?.disconnected(generation)
        inputLeases.clear()
        context?.let { app ->
            scope.launch {
                captureResult("Could not recover Android input.") { app.contentResolver.call("content://${app.packageName}.adb-input".toUri(), "recover", null, Bundle()) }.handleFailure { Log.w("AdbConnection", it) }
            }
        }
        stream = null
        val active = attempt
        attempt = null
        active?.close()
        pending.values.forEach { it.complete(Result.Failure(DeviceError("adb_disconnected", "Android debugging disconnected."))) }
        pending.clear()
        if (reconnect && wasConnected) onReconnect?.invoke()
    }

    private class Attempt(val client: Manager) {
        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 250 }
        private val lock = Any()
        private var bootstrap: AdbStream? = null
        private var socket: Socket? = null
        private var closed = false

        fun launch(channel: AdbStream) = synchronized(lock) {
            if (closed) channel.close() else bootstrap = channel
        }

        fun accept(secret: String, ensureActive: () -> Unit): Result<Socket, String> {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (System.nanoTime() < deadline) {
                ensureActive()
                val candidate = try { listener.accept() } catch (_: SocketTimeoutException) { continue }
                synchronized(lock) {
                    if (closed) {
                        candidate.close()
                        return Result.Failure("The Android debugging helper stopped.")
                    }
                    socket = candidate
                }
                var authenticated = false
                try {
                    candidate.soTimeout = 500
                    if (authenticateHelper(candidate, secret) is Result.Success) {
                        ensureActive()
                        candidate.soTimeout = 0
                        listener.close()
                        authenticated = true
                        return Result.Success(candidate)
                    }
                } finally {
                    if (!authenticated) {
                        candidate.close()
                        synchronized(lock) { if (socket === candidate) socket = null }
                    }
                }
            }
            return Result.Failure("The Android debugging helper did not connect.")
        }

        fun closeBootstrap() = synchronized(lock) {
            captureResult("Could not close Android debugging listener.") { listener.close() }.handleFailure { Log.w("AdbConnection", it) }
            val channel = bootstrap
            bootstrap = null
            captureResult("Could not close Android debugging bootstrap.") { channel?.close() }.handleFailure { Log.w("AdbConnection", it) }
            captureResult("Could not disconnect Android debugging.") { client.disconnect() }.handleFailure { Log.w("AdbConnection", it) }
        }

        fun close() = synchronized(lock) {
            closed = true
            captureResult("Could not close Android debugging stream.") { socket?.close() }.handleFailure { Log.w("AdbConnection", it) }
            socket = null
            closeBootstrap()
        }
    }

    private class Manager(val identity: Pair<PrivateKey, Certificate>) : AbsAdbConnectionManager() {
        init {
            api = Build.VERSION.SDK_INT
            setTimeout(10, TimeUnit.SECONDS)
            isThrowOnUnauthorised = false
        }

        override fun getPrivateKey(): PrivateKey = identity.first
        override fun getCertificate(): Certificate = identity.second
        override fun getDeviceName(): String = "MyBot"
    }

}
