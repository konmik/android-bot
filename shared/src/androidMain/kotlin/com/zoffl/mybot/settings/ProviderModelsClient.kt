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
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

internal fun interface ProviderConnectionFactory {
    suspend operator fun invoke(id: String, owner: String, cwd: String): AgentConnection
}

class ProviderModelsClient internal constructor(
    private val context: suspend () -> ProviderContext,
    private val waitForIdle: suspend (Long) -> Unit = { delay(it) },
    private val openConnection: ProviderConnectionFactory,
) : AutoCloseable {
    private data class ReceivedResponse(val event: JsonObject, val catalogVersion: Long)

    constructor(application: Application, context: suspend () -> ProviderContext = { ProviderContext() }) : this(
        context,
        openConnection = { id, owner, cwd -> AgentEnvironment(application).openSettings(id, owner, cwd) },
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operations = Mutex()
    private val ids = AtomicLong()
    @Volatile private var connection: AgentConnection? = null
    private var writer: BufferedWriter? = null
    private val pending = ConcurrentHashMap<String, CompletableDeferred<ReceivedResponse>>()
    private val mutableAuth = MutableStateFlow(ProviderAuthState())
    val auth = mutableAuth.asStateFlow()
    private val mutableCatalog = MutableStateFlow<ProviderCatalog?>(null)
    val catalog = mutableCatalog.asStateFlow()
    private var catalogVersion = 0L
    private val mutableFailure = MutableStateFlow<String?>(null)
    val failure = mutableFailure.asStateFlow()
    private var generation = 0L
    private var connectedCwd: String? = null
    private val stateLock = Any()
    @Volatile private var closed = false
    private val authCancellations = AtomicLong()
    private val mutableWorking = MutableStateFlow(false)
    val working = mutableWorking.asStateFlow()
    private var uiVisible = false
    private var activeRequests = 0
    private var idleJob: Job? = null
    private var idleGeneration = 0L

    fun setUiVisible(visible: Boolean) = synchronized(stateLock) {
        if (uiVisible == visible) return@synchronized
        uiVisible = visible
        updateLifetime()
    }

    private fun updateLifetime() {
        val busy = !closed && (activeRequests > 0 || mutableAuth.value.running || mutableCatalog.value?.refreshing == true)
        mutableWorking.value = busy
        if (closed || uiVisible || busy || connection == null) {
            idleGeneration++
            idleJob?.cancel()
            idleJob = null
        } else if (idleJob == null) {
            val expectedGeneration = ++idleGeneration
            val expectedConnection = connection
            idleJob = scope.launch {
                waitForIdle(900_000)
                synchronized(stateLock) {
                    if (idleGeneration == expectedGeneration && connection === expectedConnection && !closed && !uiVisible && !mutableWorking.value) {
                        release()
                    }
                }
            }
        }
    }

    private suspend fun connect(requestContext: ProviderContext, requestGeneration: Long): AgentConnection {
        synchronized(stateLock) {
            checkGeneration(requestGeneration)
            connection?.takeIf { connectedCwd == requestContext.cwd }?.let { return it }
            release()
            if (connectedCwd != requestContext.cwd) mutableCatalog.value = null
        }
        val owner = DeviceControl.register(com.zoffl.mybot.device.DisplayPolicy.VirtualOnly)
        val opened = try {
            withContext(NonCancellable) { openConnection(UUID.randomUUID().toString(), owner, requestContext.cwd) }
        } catch (error: Exception) { DeviceControl.unregister(owner); throw error }
        try {
            currentCoroutineContext().ensureActive()
            synchronized(stateLock) {
                checkGeneration(requestGeneration)
                connection = opened
                connectedCwd = requestContext.cwd
                writer = opened.output.bufferedWriter()
                mutableFailure.value = null
            }
        } catch (error: Exception) {
            opened.close()
            DeviceControl.unregister(owner)
            throw error
        }
        scope.launch {
            try {
                opened.input.bufferedReader().useLines { lines -> lines.forEach { line -> synchronized(stateLock) {
                    if (connection !== opened) return@synchronized
                    val event = appJson.parseToJsonElement(line).jsonObject
                    when (event["type"]?.jsonPrimitive?.content) {
                        "response" -> pending.remove(event["id"]?.jsonPrimitive?.content)?.complete(ReceivedResponse(event, catalogVersion))
                        "catalog" -> {
                            mutableCatalog.value = appJson.decodeFromJsonElement(event.getValue("data"))
                            catalogVersion++
                        }
                        "auth_prompt" -> mutableAuth.update { if (it.running) it.copy(prompt = appJson.decodeFromJsonElement(event.getValue("prompt"))) else it }
                        "auth_prompt_closed" -> {
                            val promptId = event.getValue("promptId").jsonPrimitive.content
                            mutableAuth.update { if (it.prompt?.id == promptId) it.copy(prompt = null) else it }
                        }
                        "auth_event" -> {
                            val notification = event.getValue("event").jsonObject
                            mutableAuth.update { if (it.running) it.copy(
                                message = notification["message"]?.jsonPrimitive?.content ?: notification["instructions"]?.jsonPrimitive?.content,
                                url = notification["url"]?.jsonPrimitive?.content ?: notification["verificationUri"]?.jsonPrimitive?.content ?: notification["links"]?.jsonArray?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.content ?: it.url,
                                eventType = notification["type"]?.jsonPrimitive?.content?.takeIf { type -> type == "auth_url" || type == "device_code" } ?: it.eventType,
                                userCode = notification["userCode"]?.jsonPrimitive?.content ?: it.userCode,
                            ) else it }
                        }
                        "fatal" -> error(event["error"]?.jsonPrimitive?.content ?: "Provider settings stopped.")
                    }
                    updateLifetime()
                } } }
                error("Provider settings stopped.")
            } catch (error: Exception) {
                synchronized(stateLock) {
                    if (connection === opened) {
                        pending.values.forEach { it.completeExceptionally(error) }
                        pending.clear()
                        mutableAuth.update { it.copy(running = false, prompt = null) }
                        mutableCatalog.update { it?.copy(refreshing = false) }
                        mutableFailure.value = error.message ?: "Provider settings stopped."
                        release()
                        updateLifetime()
                    }
                }
            }
        }
        return opened
    }

    private fun checkGeneration(expected: Long) {
        check(!closed) { "Provider settings are closed." }
        if (generation != expected) throw CancellationException("Provider settings were closed.")
    }

    private fun write(command: JsonObject) = synchronized(stateLock) {
        val output = checkNotNull(writer) { "Provider settings are not running." }
        output.write(command.toString())
        output.newLine()
        output.flush()
    }

    private suspend fun request(type: String, fields: JsonObject = JsonObject(emptyMap()), timeout: Long = 60_000): ProviderCatalog {
        currentCoroutineContext().ensureActive()
        val (requestGeneration, authenticationGeneration) = synchronized(stateLock) {
            check(!closed) { "Provider settings are closed." }
            activeRequests++
            updateLifetime()
            generation to authCancellations.get()
        }
        try {
            return operations.withLock {
                synchronized(stateLock) { checkGeneration(requestGeneration) }
                if (type == "login") {
                    checkAuthentication(authenticationGeneration)
                    mutableAuth.value = ProviderAuthState(running = true)
                }
                try {
                    val requestContext = context()
                    val opened = connect(requestContext, requestGeneration)
                    val id = ids.incrementAndGet().toString()
                    val result = CompletableDeferred<ReceivedResponse>()
                    try {
                        synchronized(stateLock) {
                            checkGeneration(requestGeneration)
                            check(connection === opened) { "Provider settings stopped." }
                            if (type == "login") checkAuthentication(authenticationGeneration)
                            pending[id] = result
                            write(JsonObject(fields + mapOf("id" to JsonPrimitive(id), "type" to JsonPrimitive(type), "context" to appJson.encodeToJsonElement(requestContext))))
                        }
                        val received = withTimeout(timeout) { result.await() }
                        val response = received.event
                        if (type == "login") checkAuthentication(authenticationGeneration)
                        check(response["success"]?.jsonPrimitive?.boolean == true) { response["error"]?.jsonPrimitive?.content ?: "Provider operation failed." }
                        val catalog = appJson.decodeFromJsonElement<ProviderCatalog>(response.getValue("data"))
                        synchronized(stateLock) {
                            checkGeneration(requestGeneration)
                            check(connection === opened) { "Provider settings stopped." }
                            if (received.catalogVersion == catalogVersion) mutableCatalog.value = catalog
                            mutableFailure.value = null
                            checkNotNull(mutableCatalog.value)
                        }
                    } finally {
                        pending.remove(id)
                    }
                } catch (error: Exception) {
                    if (type == "login") cancelRunningAuth()
                    synchronized(stateLock) {
                        if (error !is CancellationException && !closed && generation == requestGeneration) mutableFailure.value = error.message ?: "Provider operation failed."
                    }
                    throw error
                } finally {
                    synchronized(stateLock) {
                        if (type == "login") mutableAuth.value = ProviderAuthState()
                        updateLifetime()
                    }
                }
            }
        } finally {
            synchronized(stateLock) {
                activeRequests--
                updateLifetime()
            }
        }
    }

    suspend fun load(): ProviderCatalog = request("get_catalog")

    suspend fun query(query: ProviderQuery): ProviderCatalog = request("query_catalog", buildJsonObject { put("query", appJson.encodeToJsonElement(query)) })

    suspend fun refresh(): ProviderCatalog = request("refresh_catalog")

    fun cancelRefresh() {
        synchronized(stateLock) { if (writer != null) write(buildJsonObject { put("type", "cancel_refresh") }) }
    }

    fun releaseScreen() = synchronized(stateLock) {
        generation++
        authCancellations.incrementAndGet()
        cancelRunningAuth()
        cancelRefresh()
        mutableAuth.value = ProviderAuthState()
        pending.values.forEach { it.completeExceptionally(CancellationException("Provider settings were closed.")) }
        pending.clear()
        mutableFailure.value = null
        updateLifetime()
    }

    suspend fun setDefault(model: ModelRef): ProviderCatalog = request("set_default", buildJsonObject { put("model", appJson.encodeToJsonElement(model)) })

    suspend fun login(provider: String, method: String): ProviderCatalog =
        request("login", buildJsonObject { put("provider", provider); put("method", method) }, 600_000)

    fun respond(promptId: String, value: String) = synchronized(stateLock) {
        if (mutableAuth.value.prompt?.id != promptId) return@synchronized
        write(buildJsonObject { put("type", "auth_response"); put("promptId", promptId); put("value", value) })
        mutableAuth.update { it.copy(prompt = null, message = "Submitting response...") }
    }

    fun cancelAuth() {
        authCancellations.incrementAndGet()
        cancelRunningAuth()
    }

    private fun checkAuthentication(expected: Long) {
        if (authCancellations.get() != expected) throw CancellationException("Authentication cancelled.")
    }

    private fun cancelRunningAuth() = synchronized(stateLock) {
        if (writer != null) write(buildJsonObject { put("type", "cancel_auth") })
    }

    private fun release() = synchronized(stateLock) {
        idleGeneration++
        idleJob?.cancel()
        idleJob = null
        val opened = connection
        connection = null
        writer = null
        opened?.close()
    }

    override fun close() {
        synchronized(stateLock) {
            closed = true
            generation++
            release()
            updateLifetime()
        }
        pending.values.forEach { it.completeExceptionally(IllegalStateException("Provider settings are closed.")) }
        pending.clear()
        scope.cancel()
    }
}
