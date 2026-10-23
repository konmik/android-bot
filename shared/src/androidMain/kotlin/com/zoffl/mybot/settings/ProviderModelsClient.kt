package com.zoffl.mybot.settings

import android.app.Application
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.runtime.AgentConnection
import com.zoffl.mybot.runtime.AgentEnvironment
import com.zoffl.mybot.serialization.appJson
import java.io.BufferedWriter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

class ProviderModelsClient(private val application: Application) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operations = Mutex()
    private val ids = AtomicLong()
    private var connection: AgentConnection? = null
    private var writer: BufferedWriter? = null
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()
    private val mutableAuth = MutableStateFlow(ProviderAuthState())
    val auth = mutableAuth.asStateFlow()
    private val stateLock = Any()
    @Volatile private var closed = false
    @Volatile private var authCancelled = false

    private suspend fun connect() {
        check(!closed) { "Provider settings are closed." }
        if (connection != null) return
        val owner = DeviceControl.register()
        val opened = try {
            withContext(NonCancellable) { AgentEnvironment(application).openSettings(UUID.randomUUID().toString(), owner) }
        } catch (error: Exception) { DeviceControl.unregister(owner); throw error }
        synchronized(stateLock) {
            if (closed) { opened.close(); error("Provider settings are closed.") }
            connection = opened
            writer = opened.output.bufferedWriter()
        }
        scope.launch {
            try {
                opened.input.bufferedReader().useLines { lines -> lines.forEach { line -> synchronized(stateLock) {
                    if (connection !== opened) return@synchronized
                    val event = appJson.parseToJsonElement(line).jsonObject
                    when (event["type"]?.jsonPrimitive?.content) {
                        "response" -> pending.remove(event["id"]?.jsonPrimitive?.content)?.complete(event)
                        "auth_prompt" -> mutableAuth.update { it.copy(prompt = appJson.decodeFromJsonElement(event.getValue("prompt"))) }
                        "auth_prompt_closed" -> mutableAuth.update { it.copy(prompt = null) }
                        "auth_event" -> {
                            val notification = event.getValue("event").jsonObject
                            mutableAuth.update { it.copy(
                                message = notification["message"]?.jsonPrimitive?.content ?: notification["instructions"]?.jsonPrimitive?.content ?: notification["userCode"]?.jsonPrimitive?.content,
                                url = notification["url"]?.jsonPrimitive?.content ?: notification["verificationUri"]?.jsonPrimitive?.content ?: notification["links"]?.jsonArray?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.content ?: it.url,
                            ) }
                        }
                        "fatal" -> error(event["error"]?.jsonPrimitive?.content ?: "Provider settings stopped.")
                    }
                } } }
                error("Provider settings stopped.")
            } catch (error: Exception) {
                synchronized(stateLock) {
                    if (connection === opened) {
                        pending.values.forEach { it.completeExceptionally(error) }
                        pending.clear()
                        mutableAuth.update { it.copy(running = false, prompt = null) }
                        release()
                    }
                }
            }
        }
    }

    private fun write(command: JsonObject) = synchronized(stateLock) {
        val output = checkNotNull(writer) { "Provider settings are not running." }
        output.write(command.toString())
        output.newLine()
        output.flush()
    }

    private suspend fun request(type: String, fields: JsonObject = JsonObject(emptyMap()), timeout: Long = 60_000): ProviderCatalog = operations.withLock {
        connect()
        val id = ids.incrementAndGet().toString()
        val result = CompletableDeferred<JsonObject>()
        pending[id] = result
        try {
            if (type == "login" && authCancelled) throw CancellationException("Authentication cancelled.")
            write(JsonObject(fields + mapOf("id" to JsonPrimitive(id), "type" to JsonPrimitive(type))))
            val response = withTimeout(timeout) { result.await() }
            check(response["success"]?.jsonPrimitive?.boolean == true) { response["error"]?.jsonPrimitive?.content ?: "Provider operation failed." }
            appJson.decodeFromJsonElement(response.getValue("data"))
        } finally {
            pending.remove(id)
            release()
        }
    }

    suspend fun load(): ProviderCatalog = request("get_catalog")

    suspend fun setDefault(model: ModelRef): ProviderCatalog = request("set_default", buildJsonObject { put("model", appJson.encodeToJsonElement(model)) })

    suspend fun login(provider: String, method: String): ProviderCatalog {
        authCancelled = false
        mutableAuth.value = ProviderAuthState(running = true)
        try {
            return request("login", buildJsonObject { put("provider", provider); put("method", method) }, 600_000)
        } catch (error: Exception) {
            cancelAuth()
            throw error
        } finally { mutableAuth.value = ProviderAuthState() }
    }

    fun respond(promptId: String, value: String) {
        write(buildJsonObject { put("type", "auth_response"); put("promptId", promptId); put("value", value) })
        mutableAuth.update { it.copy(prompt = null) }
    }

    fun cancelAuth() {
        authCancelled = true
        synchronized(stateLock) {
            if (writer != null) write(buildJsonObject { put("type", "cancel_auth") })
        }
    }

    private fun release() = synchronized(stateLock) {
        val opened = connection
        connection = null
        writer = null
        opened?.close()
    }

    override fun close() {
        synchronized(stateLock) {
            closed = true
            release()
        }
        pending.values.forEach { it.completeExceptionally(IllegalStateException("Provider settings are closed.")) }
        pending.clear()
        scope.cancel()
    }
}
