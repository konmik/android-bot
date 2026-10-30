package com.zoffl.mybot.device

import android.content.Context
import android.util.Log
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.getOrElse
import android.annotation.SuppressLint
import androidx.core.net.toUri
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.security.PrivateKey
import java.security.cert.Certificate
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withTimeoutOrNull
import android.os.Bundle

interface AdbTargetEvents {
    fun takenOver(owner: String)
    fun disconnected()
}

data class AdbConnectionState(val connected: Boolean = false, val generation: Long = 0)

@SuppressLint("StaticFieldLeak")
class AdbConnection(private val inputLeases: AdbInputLeases, private val ioDispatcher: CoroutineDispatcher) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val writeLock = Mutex()
    private val transportLock = Any()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Result<JsonObject, DeviceError>>>()
    private val mutableState = MutableStateFlow(AdbConnectionState())
    val state = mutableState.asStateFlow()
    @Volatile private var context: Context? = null
    @Volatile private var manager: Manager? = null
    @Volatile private var stream: AdbStream? = null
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
        var started = false
        try {
            val result = withContext(ioDispatcher) {
                val client = Manager(keys)
                synchronized(transportLock) { manager = client }
                withTimeout(30.seconds) {
                    if (!runInterruptible { client.connect("127.0.0.1", port) }) return@withTimeout Result.Failure("Android debugging connection failed.")
                    val path = app.applicationInfo.sourceDir
                    val quoted = "'" + path.replace("'", "'\\''") + "'"
                    val packageName = app.packageName
                    val channel = runInterruptible { client.openStream("shell:CLASSPATH=$quoted exec app_process /system/bin com.zoffl.mybot.device.HiddenAppServer $packageName") }
                    synchronized(transportLock) { stream = channel }
                    val ready = CompletableDeferred<Result<Unit, String>>()
                    scope.launch { read(channel, ready) }
                    withTimeout(15.seconds) { ready.await() }.handleFailure { return@withTimeout Result.Failure(it) }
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
        } finally { if (!started) disconnectTransport(false) }
    }

    private fun requireContext(): Result<Context, String> = context?.let { Result.Success(it) }
        ?: Result.Failure("Device control has not started.")

    fun requireConnected(): Result<Unit, DeviceError> = if (mutableState.value.connected) Result.Success(Unit)
        else Result.Failure(DeviceError("adb_disconnected", "Connect ADB in Settings to control the phone."))

    suspend fun rpc(owner: String, operation: String, args: JsonObject = buildJsonObject {}): Result<JsonObject, DeviceError> {
        requireConnected().handleFailure { return Result.Failure(it) }
        val id = UUID.randomUUID().toString()
        val result = CompletableDeferred<Result<JsonObject, DeviceError>>()
        pending[id] = result
        try {
            withTimeout(12.seconds) {
                writeLock.withLock {
                    val channel = stream ?: return@withTimeout Result.Failure(DeviceError("adb_disconnected", "Android debugging disconnected."))
                    val data = buildJsonObject {
                        put("id", id)
                        put("owner", owner)
                        put("operation", operation)
                        put("args", args)
                    }.toString().toByteArray()
                    if (data.size > 1_000_000) return@withTimeout Result.Failure(DeviceError("invalid_arguments", "The hidden intent is too large."))
                    try {
                        withContext(ioDispatcher) {
                            channel.openOutputStream().apply { write(data); write(10); flush() }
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
                                stream?.openOutputStream()?.apply {
                                    write((buildJsonObject { put("id", UUID.randomUUID().toString()); put("operation", "cancel-unlock"); put("attempt", id) }.toString() + "\n").toByteArray())
                                    flush()
                                }
                            }.handleFailure { Log.w("AdbConnection", "${it.code}: ${it.message}") }
                        }
                    }
                }
            }
            if (operation !in setOf("capture", "display", "ping", "bind-owner")) {
                withContext(NonCancellable + ioDispatcher) { disconnectTransport() }
            }
            throw error
        } catch (error: Exception) {
            return Result.Failure(DeviceError("adb_disconnected", error.message ?: "Android debugging disconnected."))
        } finally {
            pending.remove(id)
        }
    }

    private fun read(channel: AdbStream, ready: CompletableDeferred<Result<Unit, String>>) {
        try {
            val input = BufferedReader(InputStreamReader(channel.openInputStream()))
            while (true) {
                val line = readLine(input).getOrElse { ready.complete(Result.Failure(it.message)); return } ?: break
                if (!line.startsWith("{")) continue
                val decoded = captureResult({ error -> DeviceError("failed", error.message ?: "Invalid hidden response.") }) { Json.parseToJsonElement(line).jsonObject }
                val value = decoded.getOrElse { continue }
                when (value["event"]?.jsonPrimitive?.contentOrNull) {
                    "ready" -> ready.complete(Result.Success(Unit))
                    "takeover" -> value["owner"]?.jsonPrimitive?.contentOrNull?.let { owner -> targetEvents?.takenOver(owner) }
                }
                val id = value["id"]?.jsonPrimitive?.contentOrNull ?: continue
                val promise = pending[id] ?: continue
                val failure = value["error"]?.jsonObject
                if (failure == null) promise.complete(Result.Success(value["result"]?.jsonObject ?: buildJsonObject {}))
                else {
                    val code = failure["code"]?.jsonPrimitive?.contentOrNull ?: "hidden_launch_failed"
                    val owner = value["owner"]?.jsonPrimitive?.contentOrNull
                    if (code == "user_takeover" && owner != null) targetEvents?.takenOver(owner)
                    val details = (failure["details"] as? JsonObject)
                        ?: JsonObject(failure.filterKeys { it != "code" && it != "message" }).takeIf { it.isNotEmpty() }
                    promise.complete(Result.Failure(DeviceError(code, failure["message"]?.jsonPrimitive?.contentOrNull ?: "Hidden app control failed.", details)))
                }
            }
        } catch (error: Exception) {
            ready.complete(Result.Failure(error.message ?: "The Android debugging helper stopped."))
        } finally {
            ready.complete(Result.Failure("The Android debugging helper stopped."))
            synchronized(transportLock) { if (stream === channel) disconnectTransport() }
        }
    }

    private fun readLine(input: BufferedReader): Result<String?, DeviceError> {
        val result = StringBuilder()
        while (true) {
            val value = input.read()
            if (value == -1) return Result.Success(result.toString().takeIf { it.isNotEmpty() })
            if (value == 10) return Result.Success(result.toString())
            if (result.length >= 16_777_216) return Result.Failure(DeviceError("failed", "The hidden helper response is too large."))
            if (value != 13) result.append(value.toChar())
        }
    }

    fun disconnectTransport(reconnect: Boolean = true) = synchronized(transportLock) {
        val wasConnected = mutableState.value.connected
        mutableState.value = mutableState.value.copy(connected = false, generation = mutableState.value.generation + 1)
        targetEvents?.disconnected()
        inputLeases.clear()
        context?.let { app ->
            scope.launch {
                captureResult("Could not recover Android input.") { app.contentResolver.call("content://${app.packageName}.adb-input".toUri(), "recover", null, Bundle()) }.handleFailure { Log.w("AdbConnection", it) }
            }
        }
        val channel = stream
        stream = null
        captureResult("Could not close Android debugging stream.") { channel?.close() }.handleFailure { Log.w("AdbConnection", it) }
        val client = manager
        manager = null
        captureResult("Could not disconnect Android debugging.") { client?.disconnect() }.handleFailure { Log.w("AdbConnection", it) }
        pending.values.forEach { it.complete(Result.Failure(DeviceError("adb_disconnected", "Android debugging disconnected."))) }
        pending.clear()
        if (reconnect && wasConnected) onReconnect?.invoke()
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
