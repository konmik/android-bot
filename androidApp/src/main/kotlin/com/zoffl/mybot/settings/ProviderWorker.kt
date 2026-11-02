package com.zoffl.mybot.settings

import java.io.BufferedReader
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.device.DisplayPolicy
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.result.flatMap
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.runtime.AgentConnection
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.serialization.primitive
import kotlin.uuid.Uuid
import kotlin.uuid.ExperimentalUuidApi
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

fun interface ProviderConnectionFactory {
    suspend operator fun invoke(id: String, owner: String, cwd: String): Result<AgentConnection, String>
}

fun interface ProviderEventReader {
    suspend fun read(connection: AgentConnection, onLine: (String) -> Boolean)
}

fun readProviderEvents(connection: AgentConnection, onLine: (String) -> Boolean) {
    BufferedReader(connection.input.reader()).use { reader ->
        for (line in reader.lineSequence()) if (!onLine(line)) return
    }
}

sealed interface ProviderConnectionStatus {
    data object Disconnected : ProviderConnectionStatus
    data class Opening(val id: String) : ProviderConnectionStatus
    data class Connected(val id: String) : ProviderConnectionStatus
    data object Closed : ProviderConnectionStatus
}

data class ProviderAuthenticationState(val requestId: String, val state: ProviderAuthState = ProviderAuthState())

data class ProviderWorkerState(
    val connection: ProviderConnectionStatus = ProviderConnectionStatus.Disconnected,
    val requests: Int = 0,
    val activeRequestId: String? = null,
    val authentication: ProviderAuthenticationState? = null,
    val uiVisible: Boolean = false,
    val activityRevision: Long = 0L,
) {
    val busy: Boolean get() = requests > 0
}

@OptIn(ExperimentalUuidApi::class, ExperimentalCoroutinesApi::class)
class ProviderWorker(
    private val catalogs: ProviderCatalogRepository,
    private val deviceControl: DeviceControl,
    ioDispatcher: CoroutineDispatcher,
    private val openConnection: ProviderConnectionFactory,
    private val eventReader: ProviderEventReader,
    private val waitForIdle: suspend (Long) -> Unit = { delay(it.milliseconds) },
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val operations = Mutex()
    private val lock = Any()
    private val mutableState = MutableStateFlow(ProviderWorkerState())
    val state = mutableState.asStateFlow()
    private var connection: ProviderConnection? = null
    private var pendingResponse: CompletableDeferred<Result<JsonObject, String>>? = null

    init {
        combine(state, catalogs.state) { worker, data ->
            idleConnection(worker, data.catalog?.refreshing == true)
        }.distinctUntilChanged().mapLatest { candidate ->
            if (candidate != null) {
                waitForIdle(900_000)
                currentCoroutineContext().ensureActive()
                val released = synchronized(lock) {
                    val refreshing = catalogs.state.value.catalog?.refreshing == true
                    val previous = mutableState.getAndUpdate { current ->
                        if (idleConnection(current, refreshing) == candidate) current.copy(connection = ProviderConnectionStatus.Disconnected) else current
                    }
                    if (idleConnection(previous, refreshing) != candidate) return@synchronized null
                    connection.also { connection = null; catalogs.markDisconnected("Provider settings stopped.") }
                }
                released?.close()
            }
        }.buffer(0).launchIn(scope)
    }

    private fun idleConnection(worker: ProviderWorkerState, refreshing: Boolean): Pair<String, Long>? =
        (worker.connection as? ProviderConnectionStatus.Connected)?.id
            ?.takeIf { !worker.uiVisible && !worker.busy && !refreshing }
            ?.let { it to worker.activityRevision }

    fun setUiVisible(visible: Boolean) {
        mutableState.update { current ->
            if (current.uiVisible == visible) current
            else current.copy(uiVisible = visible, activityRevision = current.activityRevision + 1)
        }
    }

    private suspend fun connect(requestContext: ProviderContext): Result<ProviderConnection, String> {
        val id = Uuid.random().toString()
        synchronized(lock) {
            if (state.value.connection == ProviderConnectionStatus.Closed) return Result.Failure("Provider settings are closed.")
            connection?.let { return Result.Success(it) }
            mutableState.update { it.copy(connection = ProviderConnectionStatus.Opening(id)) }
        }
        var owner: String? = null
        var acquired: AgentConnection? = null
        var installed = false
        try {
            val registered = deviceControl.register(DisplayPolicy.VirtualOnly)
            owner = registered
            val transport = withContext(NonCancellable) {
                openConnection(id, registered, requestContext.cwd).also { if (it is Result.Success) acquired = it.value }
            }.getOrElse { currentCoroutineContext().ensureActive(); return Result.Failure(it) }
            currentCoroutineContext().ensureActive()
            val resource = ProviderConnection(id, transport)
            synchronized(lock) {
                if (state.value.connection != ProviderConnectionStatus.Opening(id)) return Result.Failure("Provider settings are closed.")
                catalogs.setActiveSource(id)
                connection = resource
                mutableState.update { it.copy(connection = ProviderConnectionStatus.Connected(id)) }
                installed = true
            }
            scope.launch {
                val stopped = captureResult({ it.message ?: "Provider settings stopped." }) { eventReader.read(transport) { receive(resource, it) } }
                disconnect(resource, (stopped as? Result.Failure)?.error ?: "Provider settings stopped.")
            }
            return Result.Success(resource)
        } finally {
            releaseUninstalledConnection(id, installed, acquired, owner)
        }
    }

    private fun releaseUninstalledConnection(id: String, installed: Boolean, acquired: AgentConnection?, owner: String?) {
        if (installed) return
        mutableState.update { current ->
            if (current.connection == ProviderConnectionStatus.Opening(id)) current.copy(connection = ProviderConnectionStatus.Disconnected) else current
        }
        try { acquired?.close() } finally { owner?.let { deviceControl.unregister(it) } }
    }

    private fun receive(resource: ProviderConnection, line: String): Boolean {
        val event = appJson.parseToJsonElement(line).jsonObject
        val type = event.primitive("type")?.content
        if (type == "fatal") {
            disconnect(resource, event.primitive("error")?.content ?: "Provider settings stopped.")
            return false
        }
        val sourceId = resource.state.value.id
        if (type in setOf("auth_prompt", "auth_prompt_closed", "auth_event")) {
            mutableState.update { current ->
                val auth = current.authentication
                if (auth == null || !auth.state.running || (current.connection as? ProviderConnectionStatus.Connected)?.id != sourceId || auth.requestId != event.primitive("requestId")?.content) current
                else current.copy(authentication = auth.copy(state = auth.state.receive(event)))
            }
            return true
        }
        val response = synchronized(lock) {
            if (connection !== resource) return false
            when (type) {
                "catalog" -> {
                    val catalog = appJson.decodeFromJsonElement<ProviderCatalog>(event.getValue("data"))
                    if (catalogs.state.value.catalog?.refreshing == true || catalog.refreshing) {
                        mutableState.update { it.copy(activityRevision = it.activityRevision + 1) }
                    }
                    catalogs.publish(catalog)
                    null
                }
                "response" -> if (state.value.activeRequestId == event.primitive("id")?.content) pendingResponse else null
                else -> null
            }
        }
        response?.complete(Result.Success(event))
        return true
    }

    private fun disconnect(resource: ProviderConnection, message: String) {
        val response = synchronized(lock) {
            if (connection !== resource) return
            connection = null
            catalogs.markDisconnected(message)
            mutableState.update { it.copy(connection = ProviderConnectionStatus.Disconnected,
                authentication = it.authentication?.let { auth -> auth.copy(state = auth.state.copy(running = false, prompt = null)) }) }
            pendingResponse
        }
        response?.complete(Result.Failure(message))
        resource.close()
    }

    suspend fun execute(
        resolveContext: suspend () -> Result<ProviderContext, String>,
        type: String,
        fields: JsonObject = JsonObject(emptyMap()),
        query: ProviderQuery? = null,
        interaction: AuthenticationInteraction? = null,
    ): Result<ProviderCatalog, String> = coroutineScope {
        currentCoroutineContext().ensureActive()
        val id = Uuid.random().toString()
        val login = type == "login"
        val caller = currentCoroutineContext().job
        val admitted = mutableState.getAndUpdate { current ->
            if (current.connection == ProviderConnectionStatus.Closed || login && current.authentication != null) current
            else current.copy(requests = current.requests + 1, activityRevision = current.activityRevision + 1,
                authentication = if (login) ProviderAuthenticationState(id) else current.authentication)
        }
        if (admitted.connection == ProviderConnectionStatus.Closed) return@coroutineScope Result.Failure("Provider settings are closed.")
        if (login && admitted.authentication != null) return@coroutineScope Result.Failure("Authentication is already running.")
        var resource: ProviderConnection? = null
        fun cancelAuthentication() {
            val active = resource ?: return
            if (!login) return
            active.enqueue(buildJsonObject { put("type", "cancel_auth"); put("requestId", id) }).handleFailure { }
            active.write().handleFailure { }
        }
        try {
            val result = operations.withLock {
                val context = resolveContext().getOrElse { return@withLock Result.Failure(it) }
                currentCoroutineContext().ensureActive()
                if (state.value.connection == ProviderConnectionStatus.Closed) return@withLock Result.Failure("Provider settings are closed.")
                query?.let { catalogs.reuseCachedQuery(context, it) }?.let { return@withLock Result.Success(it) }
                val version = catalogs.state.value.version
                val active = connect(context).getOrElse { return@withLock Result.Failure(it) }
                resource = active
                val response = CompletableDeferred<Result<JsonObject, String>>()
                synchronized(lock) {
                    if (connection !== active) return@withLock Result.Failure("Provider settings stopped.")
                    pendingResponse = response
                    mutableState.update { it.copy(activeRequestId = id, authentication =
                        it.authentication?.let { auth -> if (auth.requestId == id) auth.copy(state = auth.state.copy(running = true)) else auth }) }
                }
                val observation = interaction?.let { ui -> launch(start = CoroutineStart.UNDISPATCHED) {
                    state.map { it.authentication?.takeIf { auth -> auth.requestId == id }?.state }.filterNotNull()
                        .distinctUntilChanged().collectLatest { auth ->
                            ui.onStateChanged(auth)
                            val prompt = auth.prompt
                            if (prompt != null && auth.running && auth.submission == null) {
                                val answer = ui.requestAnswer(prompt)
                                val submission = Uuid.random().toString()
                                mutableState.update { current ->
                                    val currentAuth = current.authentication
                                    if (currentAuth?.requestId != id || currentAuth.state.prompt?.id != prompt.id) current
                                    else current.copy(authentication = currentAuth.copy(state = currentAuth.state.copy(submission = submission)))
                                }
                                if (state.value.authentication?.state?.submission == submission) {
                                    val sent = active.write(buildJsonObject { put("type", "auth_response"); put("promptId", prompt.id); put("value", answer) }, caller)
                                    mutableState.update { current ->
                                        val currentAuth = current.authentication
                                        if (currentAuth?.requestId != id || currentAuth.state.submission != submission) current
                                        else current.copy(authentication = currentAuth.copy(state = currentAuth.state.copy(submission = null,
                                            prompt = if (sent is Result.Success && currentAuth.state.prompt?.id == prompt.id) null else currentAuth.state.prompt,
                                            message = if (sent is Result.Success && currentAuth.state.prompt?.id == prompt.id) "Submitting response..." else currentAuth.state.message,
                                            error = (sent as? Result.Failure)?.error)))
                                    }
                                }
                            }
                        }
                } }
                try {
                    currentCoroutineContext().ensureActive()
                    active.write(JsonObject(fields + mapOf("id" to JsonPrimitive(id), "type" to JsonPrimitive(type), "context" to appJson.encodeToJsonElement(context))), caller)
                        .handleFailure { return@withLock Result.Failure(it) }
                    val received = try { withTimeout((if (login) 600_000 else 60_000).milliseconds) { response.await() } }
                    catch (_: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); return@withLock Result.Failure("Provider operation timed out.") }
                        .getOrElse { return@withLock Result.Failure(it) }
                    if ((received["success"] as? JsonPrimitive)?.booleanOrNull != true) return@withLock Result.Failure((received["error"] as? JsonPrimitive)?.content ?: "Provider operation failed.")
                    captureResult("Provider operation failed.") { appJson.decodeFromJsonElement<ProviderCatalog>(received.getValue("data")) }.flatMap { catalog ->
                        synchronized(lock) {
                            caller.ensureActive()
                            catalogs.acceptReply(active.state.value.id, context, query, catalog, version)
                        }
                    }
                } finally {
                    observation?.cancel()
                    synchronized(lock) {
                        pendingResponse = null
                        mutableState.update { it.copy(activeRequestId = null) }
                    }
                }
            }
            if (result is Result.Failure) cancelAuthentication()
            result
        } catch (cancelled: CancellationException) {
            cancelAuthentication()
            throw cancelled
        } finally {
            mutableState.update { it.copy(requests = it.requests - 1,
                authentication = it.authentication?.takeUnless { auth -> auth.requestId == id }) }
            interaction?.onStateChanged(ProviderAuthState())
        }
    }

    override fun close() {
        val stopped = synchronized(lock) {
            if (state.value.connection == ProviderConnectionStatus.Closed) return
            catalogs.markDisconnected("Provider settings are closed.")
            mutableState.update { it.copy(connection = ProviderConnectionStatus.Closed) }
            (connection to pendingResponse).also { connection = null }
        }
        stopped.second?.complete(Result.Failure("Provider settings are closed."))
        stopped.first?.close()
        scope.cancel()
    }
}
