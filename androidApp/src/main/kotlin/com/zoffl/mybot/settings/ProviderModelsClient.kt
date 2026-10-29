package com.zoffl.mybot.settings

import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.runtime.AgentConnection
import com.zoffl.mybot.serialization.appJson
import java.io.BufferedWriter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import com.zoffl.mybot.device.DisplayPolicy

fun interface ProviderConnectionFactory {
    suspend operator fun invoke(id: String, owner: String, cwd: String): AgentConnection
}

class ProviderModelsClient constructor(
    private val context: suspend () -> ProviderContext,
    private val waitForIdle: suspend (Long) -> Unit = { delay(it.milliseconds) },
    private val openConnection: ProviderConnectionFactory,
) : ProviderSession {
    private data class ReceivedResponse(val event: JsonObject, val catalogVersion: Long)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operations = Mutex()
    private val ids = AtomicLong()
    @Volatile private var connection: AgentConnection? = null
    private var writer: BufferedWriter? = null
    private val pending = ConcurrentHashMap<String, CompletableDeferred<ReceivedResponse>>()
    private val authentication = ProviderAuthentication()
    override val auth = authentication.state
    private val catalogs = ProviderCatalogState()
    override val catalog = catalogs.catalog
    override val failure = catalogs.failure
    private var generation = 0L
    private var connectedCwd: String? = null
    private val stateLock = Any()
    @Volatile private var closed = false
    private val mutableWorking = MutableStateFlow(false)
    override val working = mutableWorking.asStateFlow()
    private var uiVisible = false
    private var activeRequests = 0
    private var idleJob: Job? = null
    private var idleGeneration = 0L

    override fun setUiVisible(visible: Boolean) = synchronized(stateLock) {
        if (uiVisible == visible) return@synchronized
        uiVisible = visible
        updateLifetime()
    }

    private fun updateLifetime() {
        val busy = !closed && (activeRequests > 0 || auth.value.running || catalog.value?.refreshing == true)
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
            if (connectedCwd != requestContext.cwd) catalogs.clear()
        }
        val owner = DeviceControl.register(DisplayPolicy.VirtualOnly)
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
                catalogs.clearFailure()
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
                        "response" -> pending.remove(event["id"]?.jsonPrimitive?.content)?.complete(ReceivedResponse(event, catalogs.version))
                        "catalog" -> catalogs.receive(appJson.decodeFromJsonElement(event.getValue("data")))
                        "auth_prompt", "auth_prompt_closed", "auth_event" -> authentication.receive(event)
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
                        authentication.disconnected()
                        catalogs.disconnected(error.message ?: "Provider settings stopped.")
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
            generation to authentication.generation
        }
        try {
            return operations.withLock {
                synchronized(stateLock) { checkGeneration(requestGeneration) }
                if (type == "login") {
                    authentication.begin(authenticationGeneration)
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
                            if (type == "login") authentication.check(authenticationGeneration)
                            pending[id] = result
                            write(JsonObject(fields + mapOf("id" to JsonPrimitive(id), "type" to JsonPrimitive(type), "context" to appJson.encodeToJsonElement(requestContext))))
                        }
                        val received = withTimeout(timeout.milliseconds) { result.await() }
                        val response = received.event
                        if (type == "login") authentication.check(authenticationGeneration)
                        check(response["success"]?.jsonPrimitive?.boolean == true) { response["error"]?.jsonPrimitive?.content ?: "Provider operation failed." }
                        val catalog = appJson.decodeFromJsonElement<ProviderCatalog>(response.getValue("data"))
                        synchronized(stateLock) {
                            checkGeneration(requestGeneration)
                            check(connection === opened) { "Provider settings stopped." }
                            catalogs.publish(catalog, received.catalogVersion)
                        }
                    } finally {
                        pending.remove(id)
                    }
                } catch (error: Exception) {
                    if (type == "login") cancelRunningAuth()
                    synchronized(stateLock) {
                        if (error !is CancellationException && !closed && generation == requestGeneration) catalogs.fail(error.message ?: "Provider operation failed.")
                    }
                    throw error
                } finally {
                    synchronized(stateLock) {
                        if (type == "login") authentication.finish()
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

    override suspend fun load(): ProviderCatalog = request("get_catalog")

    override suspend fun query(query: ProviderQuery): ProviderCatalog = request("query_catalog", buildJsonObject { put("query", appJson.encodeToJsonElement(query)) })

    override suspend fun refresh(): ProviderCatalog = request("refresh_catalog")

    override fun cancelRefresh() {
        synchronized(stateLock) { if (writer != null) write(buildJsonObject { put("type", "cancel_refresh") }) }
    }

    override fun cancelRequests() = synchronized(stateLock) {
        generation++
        authentication.cancel()
        cancelRunningAuth()
        cancelRefresh()
        authentication.finish()
        pending.values.forEach { it.completeExceptionally(CancellationException("Provider settings were closed.")) }
        pending.clear()
        catalogs.clearFailure()
        updateLifetime()
    }

    override suspend fun setDefault(model: ModelRef): ProviderCatalog = request("set_default", buildJsonObject { put("model", appJson.encodeToJsonElement(model)) })

    override suspend fun login(provider: String, method: String): ProviderCatalog =
        request("login", buildJsonObject { put("provider", provider); put("method", method) }, 600_000)

    override fun respond(promptId: String, value: String) = synchronized(stateLock) {
        if (auth.value.prompt?.id != promptId) return@synchronized
        write(buildJsonObject { put("type", "auth_response"); put("promptId", promptId); put("value", value) })
        authentication.submitted(promptId)
    }

    override fun cancelAuth() {
        authentication.cancel()
        cancelRunningAuth()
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
