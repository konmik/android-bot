package com.zoffl.mybot.settings

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.result.handleFailure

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
import kotlinx.coroutines.TimeoutCancellationException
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
    suspend operator fun invoke(id: String, owner: String, cwd: String): Result<AgentConnection, String>
}

class ProviderModelsClient constructor(
    private val context: suspend () -> Result<ProviderContext, String>,
    private val waitForIdle: suspend (Long) -> Unit = { delay(it.milliseconds) },
    private val openConnection: ProviderConnectionFactory,
) : ProviderSession {
    private data class ReceivedResponse(val event: JsonObject, val catalogVersion: Long)
    private data class QueryKey(val context: ProviderContext, val query: ProviderQuery)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operations = Mutex()
    private val ids = AtomicLong()
    @Volatile private var connection: AgentConnection? = null
    private var writer: BufferedWriter? = null
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Result<ReceivedResponse, String>>>()
    private val authentication = ProviderAuthentication()
    override val auth = authentication.state
    private val catalogs = ProviderCatalogState()
    override val catalog = catalogs.catalog
    override val failure = catalogs.failure
    private var generation = 0L
    private val queries = LinkedHashMap<QueryKey, ProviderCatalog>(16, 0.75f, true)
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

    private suspend fun connect(requestContext: ProviderContext, requestGeneration: Long): Result<AgentConnection, String> {
        synchronized(stateLock) {
            checkGeneration(requestGeneration).handleFailure { return Result.Failure(it) }
            connection?.let { return Result.Success(it) }
        }
        val owner = DeviceControl.register(DisplayPolicy.VirtualOnly)
        var acquired: AgentConnection? = null
        var committed = false
        val opened = try {
            val candidate = withContext(NonCancellable) {
                openConnection(UUID.randomUUID().toString(), owner, requestContext.cwd).also {
                    if (it is Result.Success) acquired = it.value
                }
            }.getOrElse {
                currentCoroutineContext().ensureActive()
                return Result.Failure(it)
            }
            currentCoroutineContext().ensureActive()
            synchronized(stateLock) {
                checkGeneration(requestGeneration).handleFailure { return Result.Failure(it) }
                writer = candidate.output.bufferedWriter()
                connection = candidate
                catalogs.clearFailure()
                committed = true
            }
            candidate
        } finally {
            if (!committed) {
                try { acquired?.close() }
                finally { DeviceControl.unregister(owner) }
            }
        }
        scope.launch {
            val stopped = captureResult({ error -> error.message ?: "Provider settings stopped." }) {
                opened.input.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        synchronized(stateLock) {
                            if (connection !== opened) return@synchronized
                            val event = appJson.parseToJsonElement(line).jsonObject
                            when (event["type"]?.jsonPrimitive?.content) {
                                "response" -> pending.remove(event["id"]?.jsonPrimitive?.content)?.complete(Result.Success(ReceivedResponse(event, catalogs.version)))
                                "catalog" -> {
                                    val catalog = appJson.decodeFromJsonElement<ProviderCatalog>(event.getValue("data"))
                                    invalidateQueries(catalog)
                                    catalogs.receive(catalog)
                                }
                                "auth_prompt", "auth_prompt_closed", "auth_event" -> authentication.receive(event)
                                "fatal" -> {
                                    disconnect(opened, event["error"]?.jsonPrimitive?.content ?: "Provider settings stopped.")
                                    return@useLines
                                }
                            }
                            updateLifetime()
                        }
                    }
                }
            }
            val message = when (stopped) {
                is Result.Success -> "Provider settings stopped."
                is Result.Failure -> stopped.error
            }
            disconnect(opened, message)
        }
        return Result.Success(opened)
    }

    private fun disconnect(opened: AgentConnection, message: String) = synchronized(stateLock) {
        if (connection === opened) {
            pending.values.forEach { it.complete(Result.Failure(message)) }
            pending.clear()
            authentication.disconnected()
            catalogs.disconnected(message)
            release()
            updateLifetime()
        }
    }

    private fun checkGeneration(expected: Long): Result<Unit, String> {
        if (closed) return Result.Failure("Provider settings are closed.")
        if (generation != expected) throw CancellationException("Provider settings were closed.")
        return Result.Success(Unit)
    }

    private fun write(command: JsonObject): Result<Unit, String> = synchronized(stateLock) {
        val output = writer ?: return@synchronized Result.Failure("Provider settings are not running.")
        captureResult({ error -> error.message ?: "Provider settings stopped." }) {
            output.write(command.toString())
            output.newLine()
            output.flush()
        }
    }

    private fun invalidateQueries(catalog: ProviderCatalog) {
        if (catalogs.catalog.value?.copy(refreshing = false, refreshError = null) != catalog.copy(refreshing = false, refreshError = null)) queries.clear()
    }

    private suspend fun request(type: String, fields: JsonObject = JsonObject(emptyMap()), timeout: Long = 60_000, query: ProviderQuery? = null): Result<ProviderCatalog, String> {
        currentCoroutineContext().ensureActive()
        val (requestGeneration, authenticationGeneration) = synchronized(stateLock) {
            if (closed) return Result.Failure("Provider settings are closed.")
            activeRequests++
            updateLifetime()
            generation to authentication.generation
        }
        try {
            val outcome = operations.withLock {
                synchronized(stateLock) { checkGeneration(requestGeneration) }.handleFailure { return@withLock Result.Failure(it) }
                if (type == "login") authentication.begin(authenticationGeneration)
                try {
                    val requestContext = context().getOrElse { return@withLock Result.Failure(it) }
                    val key = query?.let { QueryKey(requestContext, it) }
                    synchronized(stateLock) {
                        if (key != null) queries[key]?.let { cached ->
                            return@withLock Result.Success(cached.copy(refreshing = catalog.value?.refreshing == true, refreshError = catalog.value?.refreshError))
                        }
                    }
                    val opened = connect(requestContext, requestGeneration).getOrElse { return@withLock Result.Failure(it) }
                    val id = ids.incrementAndGet().toString()
                    val result = CompletableDeferred<Result<ReceivedResponse, String>>()
                    var sentCatalogVersion = 0L
                    try {
                        synchronized(stateLock) {
                            checkGeneration(requestGeneration).handleFailure { return@withLock Result.Failure(it) }
                            if (connection !== opened) return@withLock Result.Failure("Provider settings stopped.")
                            if (type == "login") authentication.ensureCurrent(authenticationGeneration)
                            sentCatalogVersion = catalogs.version
                            pending[id] = result
                            write(JsonObject(fields + mapOf("id" to JsonPrimitive(id), "type" to JsonPrimitive(type), "context" to appJson.encodeToJsonElement(requestContext))))
                                .handleFailure { return@withLock Result.Failure(it) }
                        }
                        val receivedResult = try {
                            withTimeout(timeout.milliseconds) { result.await() }
                        } catch (_: TimeoutCancellationException) {
                            currentCoroutineContext().ensureActive()
                            return@withLock Result.Failure("Provider operation timed out.")
                        }
                        val received = receivedResult.getOrElse { return@withLock Result.Failure(it) }
                        val response = received.event
                        if (type == "login") authentication.ensureCurrent(authenticationGeneration)
                        if ((response["success"] as? JsonPrimitive)?.booleanOrNull != true) return@withLock Result.Failure((response["error"] as? JsonPrimitive)?.content ?: "Provider operation failed.")
                        val catalog = captureResult("Provider operation failed.") { appJson.decodeFromJsonElement<ProviderCatalog>(response.getValue("data")) }
                            .getOrElse { return@withLock Result.Failure(it) }
                        synchronized(stateLock) {
                            checkGeneration(requestGeneration).handleFailure { return@withLock Result.Failure(it) }
                            if (connection !== opened) return@withLock Result.Failure("Provider settings stopped.")
                            if (key != null) {
                                if (sentCatalogVersion == catalogs.version) {
                                    queries[key] = catalog
                                    if (queries.size > 32) queries.remove(queries.keys.first())
                                }
                                Result.Success(catalog)
                            } else {
                                if (received.catalogVersion == catalogs.version) invalidateQueries(catalog)
                                catalogs.publish(catalog, received.catalogVersion)
                            }
                        }
                    } finally { pending.remove(id) }
                } catch (cancelled: CancellationException) {
                    if (type == "login") cancelRunningAuth()
                    throw cancelled
                } finally {
                    synchronized(stateLock) {
                        if (type == "login") authentication.finish()
                        updateLifetime()
                    }
                }
            }
            if (outcome is Result.Failure) {
                if (type == "login") cancelRunningAuth()
                synchronized(stateLock) {
                    if (!closed && generation == requestGeneration && query == null) catalogs.fail(outcome.error)
                }
            }
            return outcome
        } finally {
            synchronized(stateLock) {
                activeRequests--
                updateLifetime()
            }
        }
    }

    override suspend fun load(): Result<ProviderCatalog, String> = request("get_catalog")

    override suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> = request("query_catalog", buildJsonObject { put("query", appJson.encodeToJsonElement(query)) }, query = query)

    override suspend fun refresh(): Result<ProviderCatalog, String> = request("refresh_catalog")

    override fun cancelRefresh() {
        synchronized(stateLock) { if (writer != null) write(buildJsonObject { put("type", "cancel_refresh") }).handleFailure { catalogs.fail(it) } }
    }

    override fun cancelRequests() = synchronized(stateLock) {
        generation++
        authentication.cancel()
        cancelRunningAuth()
        cancelRefresh()
        authentication.finish()
        pending.values.forEach { it.cancel(CancellationException("Provider settings were closed.")) }
        pending.clear()
        catalogs.clearFailure()
        updateLifetime()
    }

    override suspend fun setDefault(model: ModelRef): Result<ProviderCatalog, String> = request("set_default", buildJsonObject { put("model", appJson.encodeToJsonElement(model)) })

    override suspend fun login(provider: String, method: String): Result<ProviderCatalog, String> =
        request("login", buildJsonObject { put("provider", provider); put("method", method) }, 600_000)

    override fun respond(promptId: String, value: String): Result<Unit, String> = synchronized(stateLock) {
        if (auth.value.prompt?.id != promptId) return@synchronized Result.Success(Unit)
        write(buildJsonObject { put("type", "auth_response"); put("promptId", promptId); put("value", value) }).handleFailure { return@synchronized Result.Failure(it) }
        if (!authentication.submitted(promptId)) return@synchronized Result.Success(Unit)
        Result.Success(Unit)
    }

    override fun cancelAuth() {
        authentication.cancel()
        cancelRunningAuth()
    }

    private fun cancelRunningAuth() = synchronized(stateLock) {
        if (writer != null) write(buildJsonObject { put("type", "cancel_auth") }).handleFailure { catalogs.fail(it) }
    }

    private fun release(): Unit = synchronized(stateLock) {
        idleGeneration++
        idleJob?.cancel()
        idleJob = null
        val opened = connection
        connection = null
        writer = null
        if (opened != null) opened.close()
    }

    override fun close() {
        synchronized(stateLock) {
            closed = true
            generation++
            release()
            updateLifetime()
        }
        pending.values.forEach { it.complete(Result.Failure("Provider settings are closed.")) }
        pending.clear()
        scope.cancel()
    }
}
