package com.zoffl.mybot.settings

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.result.map
import com.zoffl.mybot.result.flatMap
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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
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

fun interface ProviderEventReader {
    suspend fun read(connection: AgentConnection, onLine: (String) -> Boolean)
}

private suspend fun readProviderEvents(connection: AgentConnection, onLine: (String) -> Boolean) {
    connection.input.bufferedReader().useLines { lines ->
        for (line in lines) if (!onLine(line)) return
    }
}

class ProviderModelsClient constructor(
    private val context: suspend () -> Result<ProviderContext, String>,
    private val waitForIdle: suspend (Long) -> Unit = { delay(it.milliseconds) },
    private val deviceControl: DeviceControl,
    private val eventReader: ProviderEventReader = ProviderEventReader(::readProviderEvents),
    ioDispatcher: CoroutineDispatcher,
    private val openConnection: ProviderConnectionFactory,
) : ProviderSession, AutoCloseable {
    private data class QueryKey(val context: ProviderContext, val query: ProviderQuery)

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val operations = Mutex()
    private val ids = AtomicLong()
    @Volatile private var connection: AgentConnection? = null
    private var writer: BufferedWriter? = null
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Result<JsonObject, String>>>()
    private var activeLogin: Login? = null
    private var loading: Deferred<Result<ProviderCatalog, String>>? = null
    private var loadError: String? = null
    private val catalogs = ProviderCatalogState()
    private val mutableState = MutableStateFlow<ProviderState>(Readiness.Loading)
    override val state = mutableState.asStateFlow()
    private val queries = LinkedHashMap<QueryKey, ProviderCatalog>(16, 0.75f, true)
    private val stateLock = Any()
    @Volatile private var closed = false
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
        val busy = !closed && (activeRequests > 0 || activeLogin?.state?.value?.running == true || catalogs.state.value.catalog?.refreshing == true)
        val catalog = catalogs.state.value.catalog
        val defaultModel = catalog?.authenticatedDefaultModel
        mutableState.value = when {
            closed -> Readiness.NotSetUp
            catalog != null && defaultModel != null -> Readiness.Ready(ProviderSessionState(
                catalog, catalog.displayModels.first { it.ref == defaultModel }, busy))
            catalog != null || loadError != null -> Readiness.Partial(ProviderSetupState(catalog, loadError, busy))
            else -> Readiness.Loading
        }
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
                    if (idleGeneration == expectedGeneration && connection === expectedConnection && !closed && !uiVisible && activeRequests == 0 && activeLogin?.state?.value?.running != true && catalogs.state.value.catalog?.refreshing != true) {
                        release()
                    }
                }
            }
        }
    }

    private suspend fun connect(requestContext: ProviderContext): Result<AgentConnection, String> {
        synchronized(stateLock) {
            checkOpen().handleFailure { return Result.Failure(it) }
            connection?.let { return Result.Success(it) }
        }
        val owner = deviceControl.register(DisplayPolicy.VirtualOnly)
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
                checkOpen().handleFailure { return Result.Failure(it) }
                writer = candidate.output.bufferedWriter()
                connection = candidate
                committed = true
            }
            candidate
        } finally {
            if (!committed) {
                try { acquired?.close() }
                finally { deviceControl.unregister(owner) }
            }
        }
        scope.launch {
            val stopped = captureResult({ error -> error.message ?: "Provider settings stopped." }) {
                eventReader.read(opened) { line ->
                    synchronized(stateLock) {
                        if (connection !== opened) return@synchronized false
                        val event = appJson.parseToJsonElement(line).jsonObject
                        when (event["type"]?.jsonPrimitive?.content) {
                            "response" -> pending.remove(event["id"]?.jsonPrimitive?.content)?.complete(Result.Success(event))
                            "catalog" -> {
                                val catalog = appJson.decodeFromJsonElement<ProviderCatalog>(event.getValue("data"))
                                invalidateQueries(catalog)
                                catalogs.receive(catalog)
                                loadError = null
                            }
                            "auth_prompt", "auth_prompt_closed", "auth_event" -> activeLogin?.receive(event)
                            "fatal" -> {
                                disconnect(opened, event["error"]?.jsonPrimitive?.content ?: "Provider settings stopped.")
                                return@synchronized false
                            }
                        }
                        updateLifetime()
                        true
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
            activeLogin?.authentication?.disconnected()
            catalogs.disconnected(message)
            release()
            updateLifetime()
        }
    }

    private fun checkOpen(): Result<Unit, String> {
        if (closed) return Result.Failure("Provider settings are closed.")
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
        if (catalogs.state.value.catalog?.copy(refreshing = false, refreshError = null) != catalog.copy(refreshing = false, refreshError = null)) queries.clear()
    }

    private suspend fun request(type: String, fields: JsonObject = JsonObject(emptyMap()), timeout: Long = 60_000, query: ProviderQuery? = null, login: Login? = null): Result<ProviderCatalog, String> {
        currentCoroutineContext().ensureActive()
        val authenticationGeneration = synchronized(stateLock) {
            if (closed) return Result.Failure("Provider settings are closed.")
            activeRequests++
            updateLifetime()
            login?.authentication?.state?.value?.generation ?: 0L
        }
        try {
            val outcome = operations.withLock {
                synchronized(stateLock) { checkOpen() }.handleFailure { return@withLock Result.Failure(it) }
                synchronized(stateLock) { login?.authentication?.begin(authenticationGeneration) }
                try {
                    val requestContext = context().getOrElse { return@withLock Result.Failure(it) }
                    val key = query?.let { QueryKey(requestContext, it) }
                    synchronized(stateLock) {
                        if (key != null) queries[key]?.let { cached ->
                            return@withLock Result.Success(cached.copy(refreshing = catalogs.state.value.catalog?.refreshing == true, refreshError = catalogs.state.value.catalog?.refreshError))
                        }
                    }
                    val opened = connect(requestContext).getOrElse { return@withLock Result.Failure(it) }
                    val id = ids.incrementAndGet().toString()
                    val result = CompletableDeferred<Result<JsonObject, String>>()
                    var sentCatalogVersion = 0L
                    try {
                        currentCoroutineContext().ensureActive()
                        synchronized(stateLock) {
                            checkOpen().handleFailure { return@withLock Result.Failure(it) }
                            if (connection !== opened) return@withLock Result.Failure("Provider settings stopped.")
                            login?.authentication?.ensureCurrent(authenticationGeneration)
                            sentCatalogVersion = catalogs.state.value.version
                            login?.requestId = id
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
                        val response = receivedResult.getOrElse { return@withLock Result.Failure(it) }
                        login?.authentication?.ensureCurrent(authenticationGeneration)
                        if ((response["success"] as? JsonPrimitive)?.booleanOrNull != true) return@withLock Result.Failure((response["error"] as? JsonPrimitive)?.content ?: "Provider operation failed.")
                        val catalog = captureResult("Provider operation failed.") { appJson.decodeFromJsonElement<ProviderCatalog>(response.getValue("data")) }
                            .getOrElse { return@withLock Result.Failure(it) }
                        currentCoroutineContext().ensureActive()
                        synchronized(stateLock) {
                            checkOpen().handleFailure { return@withLock Result.Failure(it) }
                            if (connection !== opened) return@withLock Result.Failure("Provider settings stopped.")
                            if (key != null) {
                                if (sentCatalogVersion == catalogs.state.value.version) {
                                    queries[key] = catalog
                                    if (queries.size > 32) queries.remove(queries.keys.first())
                                }
                                Result.Success(catalog)
                            } else {
                                if (sentCatalogVersion == catalogs.state.value.version) invalidateQueries(catalog)
                                catalogs.publish(catalog, sentCatalogVersion).also { result ->
                                    if (result is Result.Success) loadError = null
                                }
                            }
                        }
                    } finally { pending.remove(id) }
                } catch (cancelled: CancellationException) {
                    if (login != null) cancelRunningAuth(login)
                    throw cancelled
                }
            }
            if (outcome is Result.Failure && login != null) cancelRunningAuth(login)
            return outcome
        } finally {
            synchronized(stateLock) {
                activeRequests--
                updateLifetime()
            }
        }
    }

    override suspend fun load(): Result<Unit, String> {
        val pending = synchronized(stateLock) {
            if (closed) return Result.Failure("Provider settings are closed.")
            catalogs.state.value.catalog?.let { return Result.Success(Unit) }
            loading?.takeUnless { it.isCompleted } ?: scope.async {
                synchronized(stateLock) { loadError = null; updateLifetime() }
                val result = captureResult({ error -> error.message ?: "Could not load provider settings." }) {
                    request("get_catalog")
                }.flatMap { it }
                synchronized(stateLock) {
                    if (catalogs.state.value.catalog == null && result is Result.Failure)
                        loadError = result.error.takeIf { it.isNotBlank() } ?: "Could not load provider settings."
                    updateLifetime()
                }
                result
            }.also { loading = it }
        }
        return pending.await().map { Unit }
    }

    override suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> {
        return request("query_catalog", buildJsonObject { put("query", appJson.encodeToJsonElement(query)) }, query = query)
    }

    override suspend fun refresh(): Result<Unit, String> = request("refresh_catalog").map { Unit }

    override suspend fun setDefault(model: ModelRef): Result<Unit, String> = request("set_default", buildJsonObject { put("model", appJson.encodeToJsonElement(model)) }).map { Unit }

    override fun login(provider: String, method: String): ProviderLogin = Login(provider, method)

    private inner class Login(private val provider: String, private val method: String) : ProviderLogin {
        val authentication = ProviderAuthentication()
        override val state = authentication.state
        var requestId: String? = null
        private var job: Job? = null
        private var started = false
        private var cancelled = false

        override suspend fun run(): Result<Unit, String> {
            currentCoroutineContext().ensureActive()
            val owner = currentCoroutineContext()[Job]
            synchronized(stateLock) {
                if (closed || cancelled) return Result.Failure("Authentication is closed.")
                if (started) return Result.Failure("Authentication has already started.")
                if (activeLogin != null) return Result.Failure("Authentication is already running.")
                started = true
                activeLogin = this
                job = owner
            }
            try {
                return request("login", buildJsonObject { put("provider", provider); put("method", method) }, 600_000, login = this).map { Unit }
            } finally {
                synchronized(stateLock) {
                    authentication.finish()
                    if (activeLogin === this) activeLogin = null
                    job = null
                    updateLifetime()
                }
            }
        }

        fun receive(event: JsonObject) {
            val expected = requestId ?: return
            if (!cancelled && event["requestId"]?.jsonPrimitive?.content == expected) authentication.receive(event)
        }

        override fun respond(promptId: String, value: String): Result<Unit, String> = synchronized(stateLock) {
            if (activeLogin !== this || state.value.prompt?.id != promptId) return@synchronized Result.Success(Unit)
            write(buildJsonObject { put("type", "auth_response"); put("promptId", promptId); put("value", value) }).handleFailure { return@synchronized Result.Failure(it) }
            if (!authentication.submitted(promptId)) return@synchronized Result.Success(Unit)
            Result.Success(Unit)
        }

        override fun close(): Unit = synchronized(stateLock) {
            cancelled = true
            authentication.cancel()
            authentication.finish()
            cancelRunningAuth(this)
            job?.cancel()
        }
    }

    private fun cancelRunningAuth(login: Login) = synchronized(stateLock) {
        val requestId = login.requestId ?: return@synchronized
        if (activeLogin === login && writer != null) write(buildJsonObject { put("type", "cancel_auth"); put("requestId", requestId) }).handleFailure { login.authentication.disconnected() }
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
            release()
            updateLifetime()
        }
        pending.values.forEach { it.complete(Result.Failure("Provider settings are closed.")) }
        pending.clear()
        scope.cancel()
    }
}
