package com.zoffl.mybot.device

import android.content.Context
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
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

internal interface AdbTargetEvents {
    fun takenOver(owner: String)
    fun disconnected()
}

@SuppressLint("StaticFieldLeak")
object AdbConnection {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeLock = Mutex()
    private val transportLock = Any()
    private val transportGeneration = AtomicLong()
    internal val generation get() = transportGeneration.get()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()
    private val mutableConnected = MutableStateFlow(false)
    val connected = mutableConnected.asStateFlow()
    @Volatile private var context: Context? = null
    @Volatile private var manager: Manager? = null
    @Volatile private var stream: AdbStream? = null
    @Volatile internal var targetEvents: AdbTargetEvents? = null
    private var identity: AdbIdentityStore? = null
    private fun identityStore() = identity ?: AdbIdentityStore(requireContext()).also { identity = it }
    @Volatile internal var onReconnect: (() -> Unit)? = null

    @Synchronized
    internal fun initialize(context: Context) {
        this.context = context.applicationContext
    }

    internal suspend fun connect(port: Int, currentSetup: () -> Boolean) {
        require(port in 1..65535) { "Enter a valid connection port." }
        disconnectTransport(false)
        withContext(Dispatchers.IO) {
            val client = Manager(identityStore().load())
            synchronized(transportLock) { manager = client }
            try {
                withTimeout(30.seconds) {
                    if (!runInterruptible { client.connect("127.0.0.1", port) }) {
                        throw DeviceFailure("adb_disconnected", "Android debugging connection failed.")
                    }
                    val path = requireContext().applicationInfo.sourceDir
                    val quoted = "'" + path.replace("'", "'\\''") + "'"
                    val packageName = requireContext().packageName
                    val channel = runInterruptible { client.openStream("shell:CLASSPATH=$quoted exec app_process /system/bin com.zoffl.mybot.device.HiddenAppServer $packageName") }
                    synchronized(transportLock) { stream = channel }
                    val ready = CompletableDeferred<Unit>()
                    scope.launch { read(channel, ready) }
                    withTimeout(15.seconds) { ready.await() }
                    synchronized(transportLock) {
                        if (!currentSetup() || stream !== channel) throw DeviceFailure("adb_disconnected", "The Android debugging helper stopped.")
                        mutableConnected.value = true
                    }
                }
            } catch (error: Throwable) {
                disconnectTransport(false)
                throw error
            }
        }
    }

    private fun requireContext() = context ?: error("Device control has not started.")

    internal fun requireConnected() {
        if (!mutableConnected.value) throw DeviceFailure("adb_disconnected", "Connect ADB in Settings to control the phone.")
    }

    internal suspend fun rpc(owner: String, operation: String, args: JsonObject = buildJsonObject {}): JsonObject {
        requireConnected()
        val id = UUID.randomUUID().toString()
        val result = CompletableDeferred<JsonObject>()
        pending[id] = result
        try {
            withTimeout(12.seconds) {
                writeLock.withLock {
                    val channel = stream ?: throw DeviceFailure("adb_disconnected", "Android debugging disconnected.")
                    val data = buildJsonObject {
                        put("id", id)
                        put("owner", owner)
                        put("operation", operation)
                        put("args", args)
                    }.toString().toByteArray()
                    if (data.size > 1_000_000) throw DeviceFailure("invalid_arguments", "The hidden intent is too large.")
                    try {
                        withContext(Dispatchers.IO) {
                            channel.openOutputStream().apply { write(data); write(10); flush() }
                        }
                    } finally { if (operation == "unlock-screen") data.fill(0) }
                }
                return@withTimeout result.await()
            }.let { return it }
        } catch (error: DeviceFailure) {
            throw error
        } catch (error: CancellationException) {
            if (operation == "unlock-screen") {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    kotlinx.coroutines.withTimeoutOrNull(500.milliseconds) {
                        writeLock.withLock {
                            runCatching {
                                stream?.openOutputStream()?.apply {
                                    write((buildJsonObject { put("id", UUID.randomUUID().toString()); put("operation", "cancel-unlock"); put("attempt", id) }.toString() + "\n").toByteArray())
                                    flush()
                                }
                            }
                        }
                    }
                }
            }
            if (operation !in setOf("capture", "display", "ping", "bind-owner")) {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { disconnectTransport() }
            }
            throw error
        } finally {
            pending.remove(id)
        }
    }

    private fun read(channel: AdbStream, ready: CompletableDeferred<Unit>) {
        try {
            val input = BufferedReader(InputStreamReader(channel.openInputStream()))
            while (true) {
                val line = readLine(input) ?: break
                if (!line.startsWith("{")) continue
                val value = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                when (value["event"]?.jsonPrimitive?.contentOrNull) {
                    "ready" -> ready.complete(Unit)
                    "takeover" -> value["owner"]?.jsonPrimitive?.contentOrNull?.let { owner ->
                        targetEvents?.takenOver(owner)
                    }
                }
                val id = value["id"]?.jsonPrimitive?.contentOrNull ?: continue
                val promise = pending[id] ?: continue
                val failure = value["error"]?.jsonObject
                if (failure == null) promise.complete(value["result"]?.jsonObject ?: buildJsonObject {})
                else {
                    val code = failure["code"]?.jsonPrimitive?.contentOrNull ?: "hidden_launch_failed"
                    val owner = value["owner"]?.jsonPrimitive?.contentOrNull
                    if (code == "user_takeover" && owner != null) targetEvents?.takenOver(owner)
                    promise.completeExceptionally(DeviceFailure(code,
                        failure["message"]?.jsonPrimitive?.contentOrNull ?: "Hidden app control failed."))
                }
            }
        } catch (error: Exception) {
            ready.completeExceptionally(error)
        } finally {
            ready.completeExceptionally(DeviceFailure("adb_disconnected", "The Android debugging helper stopped."))
            synchronized(transportLock) { if (stream === channel) disconnectTransport() }
        }
    }

    private fun readLine(input: BufferedReader): String? {
        val result = StringBuilder()
        while (true) {
            val value = input.read()
            if (value == -1) return result.toString().takeIf { it.isNotEmpty() }
            if (value == 10) return result.toString()
            if (result.length >= 16_777_216) throw DeviceFailure("failed", "The hidden helper response is too large.")
            if (value != 13) result.append(value.toChar())
        }
    }

    internal fun disconnectTransport(reconnect: Boolean = true) = synchronized(transportLock) {
        val wasConnected = mutableConnected.value
        mutableConnected.value = false
        transportGeneration.incrementAndGet()
        targetEvents?.disconnected()
        AdbInputLeases.clear()
        context?.let { app ->
            scope.launch {
                runCatching { app.contentResolver.call("content://${app.packageName}.adb-input".toUri(), "recover", null, android.os.Bundle()) }
            }
        }
        val channel = stream
        stream = null
        runCatching { channel?.close() }
        val client = manager
        manager = null
        runCatching { client?.disconnect() }
        pending.values.forEach { it.completeExceptionally(DeviceFailure("adb_disconnected", "Android debugging disconnected.")) }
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
