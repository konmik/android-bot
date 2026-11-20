package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.ProviderIdleTimeout


import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.primitive
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid
import kotlin.uuid.ExperimentalUuidApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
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
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderQuery

private sealed interface ProviderConnectionStatus {
    data object Disconnected : ProviderConnectionStatus
    data class Opening(val id: String) : ProviderConnectionStatus
    data class Connected(val id: String) : ProviderConnectionStatus
    data object Closed : ProviderConnectionStatus
}

private data class ProviderAuthenticationState(val requestId: String, val state: ProviderAuthState = ProviderAuthState())

private data class ProviderControlState(
    val connection: ProviderConnectionStatus = ProviderConnectionStatus.Disconnected,
    val requests: Int = 0,
    val activeRequestId: String? = null,
    val authentication: ProviderAuthenticationState? = null,
    val uiVisible: Boolean = false,
    val activityRevision: Long = 0L,
) {
    val busy: Boolean get() = requests > 0
}

data class ProviderWorkState(val working: Boolean = false, val available: Boolean = true)

private fun providerWorkState(control: ProviderControlState): ProviderWorkState {
    val available = control.connection != ProviderConnectionStatus.Closed
    return ProviderWorkState(working = available && control.busy, available = available)
}

@OptIn(ExperimentalUuidApi::class, ExperimentalCoroutinesApi::class)
class ProviderWorker(
    private val catalogs: ProviderCatalogRepository,
    private val deviceControl: AndroidDeviceControl,
    ioDispatcher: CoroutineDispatcher,
    private val host: AgentHostGateway,
    private val idleTimeout: ProviderIdleTimeout,
    private val sessions: ProjectChats,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val operations = Mutex()
    private val lock = Any()
    private val control = MutableStateFlow(ProviderControlState())
    val state: StateFlow<ProviderWorkState> = control.map(::providerWorkState).stateIn(scope, SharingStarted.Eagerly, providerWorkState(control.value))
    private var connection: AgentWorkerId? = null
    private var pendingResponse: CompletableDeferred<Result<JsonObject, String>>? = null

    init {
        combine(control, catalogs.state) { worker, data ->
            idleConnection(worker, data.catalog?.refreshing == true)
        }.distinctUntilChanged().mapLatest { candidate ->
            if (candidate != null) {
                idleTimeout.await()
                currentCoroutineContext().ensureActive()
                val released = synchronized(lock) {
                    val refreshing = catalogs.state.value.catalog?.refreshing == true
                    val previous = control.getAndUpdate { current ->
                        if (idleConnection(current, refreshing) == candidate) current.copy(connection = ProviderConnectionStatus.Disconnected) else current
                    }
                    if (idleConnection(previous, refreshing) != candidate) return@synchronized null
                    connection.also { connection = null; catalogs.markDisconnected("Provider settings stopped.") }
                }
                released?.let(::closeWorker)
            }
        }.buffer(0).launchIn(scope)
    }

    private fun idleConnection(worker: ProviderControlState, refreshing: Boolean): Pair<String, Long>? =
        (worker.connection as? ProviderConnectionStatus.Connected)?.id
            ?.takeIf { !worker.uiVisible && !worker.busy && !refreshing }
            ?.let { it to worker.activityRevision }

    fun setUiVisible(visible: Boolean) {
        control.update { current ->
            if (current.uiVisible == visible) current
            else current.copy(uiVisible = visible, activityRevision = current.activityRevision + 1)
        }
    }

    private suspend fun connect(requestContext: ProviderContext): Result<AgentWorkerId, String> {
        val id = Uuid.random().toString()
        synchronized(lock) {
            if (control.value.connection == ProviderConnectionStatus.Closed) return Result.Failure("Provider settings are closed.")
            connection?.let { return Result.Success(it) }
            control.update { it.copy(connection = ProviderConnectionStatus.Opening(id)) }
        }
        var owner: String? = null
        var acquired: AgentWorkerId? = null
        var installed = false
        try {
            val registered = deviceControl.register(DisplayPolicy.VirtualOnly)
            owner = registered
            val transport = withContext(NonCancellable) {
                host.open(id, requestContext.cwd, registered, settings = true).also { if (it is Result.Success) acquired = it.value }
            }.getOrElse { currentCoroutineContext().ensureActive(); return Result.Failure(it) }
            currentCoroutineContext().ensureActive()
            val resource = transport
            synchronized(lock) {
                if (control.value.connection != ProviderConnectionStatus.Opening(id)) return Result.Failure("Provider settings are closed.")
                catalogs.setActiveSource(id)
                connection = resource
                control.update { it.copy(connection = ProviderConnectionStatus.Connected(id)) }
                installed = true
            }
            scope.launch {
                try {
                    host.events(transport).collect { event -> receive(resource, id, event) }
                    disconnect(resource, "Provider settings stopped.")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    disconnect(resource, error.message ?: "Provider settings stopped.")
                } finally {
                    withContext(NonCancellable) { host.close(transport); host.awaitClosed(transport).handleFailure { } }
                }
            }
            return Result.Success(resource)
        } finally {
            releaseUninstalledConnection(id, installed, acquired, owner)
        }
    }

    private suspend fun releaseUninstalledConnection(id: String, installed: Boolean, acquired: AgentWorkerId?, owner: String?) {
        if (installed) return
        control.update { current ->
            if (current.connection == ProviderConnectionStatus.Opening(id)) current.copy(connection = ProviderConnectionStatus.Disconnected) else current
        }
        withContext(NonCancellable) {
            try { acquired?.let { host.close(it); host.awaitClosed(it).handleFailure { } } }
            finally { owner?.let { deviceControl.unregister(it).join() } }
        }
    }

    private fun receive(resource: AgentWorkerId, sourceId: String, event: JsonObject): Boolean {
        val type = event.primitive("type")?.content
        if (type == "fatal") {
            disconnect(resource, event.primitive("error")?.content ?: "Provider settings stopped.")
            return false
        }
        if (type in setOf("auth_prompt", "auth_prompt_closed", "auth_event")) {
            control.update { current ->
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
                        control.update { it.copy(activityRevision = it.activityRevision + 1) }
                    }
                    catalogs.publish(catalog)
                    null
                }
                "response" -> if (control.value.activeRequestId == event.primitive("id")?.content) pendingResponse else null
                else -> null
            }
        }
        response?.complete(Result.Success(event))
        return true
    }

    private fun disconnect(resource: AgentWorkerId, message: String) {
        val response = synchronized(lock) {
            if (connection !== resource) return
            connection = null
            catalogs.markDisconnected(message)
            control.update { it.copy(connection = ProviderConnectionStatus.Disconnected,
                authentication = it.authentication?.let { auth -> auth.copy(state = auth.state.copy(running = false, prompt = null)) }) }
            pendingResponse
        }
        response?.complete(Result.Failure(message))
        closeWorker(resource)
    }

    suspend fun execute(
        type: String,
        fields: JsonObject = JsonObject(emptyMap()),
        query: ProviderQuery? = null,
        interaction: AuthenticationInteraction? = null,
    ): Result<ProviderCatalog, String> = coroutineScope {
        currentCoroutineContext().ensureActive()
        val id = Uuid.random().toString()
        val login = type == "login"
        val caller = currentCoroutineContext().job
        val admitted = control.getAndUpdate { current ->
            if (current.connection == ProviderConnectionStatus.Closed || login && current.authentication != null) current
            else current.copy(requests = current.requests + 1, activityRevision = current.activityRevision + 1,
                authentication = if (login) ProviderAuthenticationState(id) else current.authentication)
        }
        if (admitted.connection == ProviderConnectionStatus.Closed) return@coroutineScope Result.Failure("Provider settings are closed.")
        if (login && admitted.authentication != null) return@coroutineScope Result.Failure("Authentication is already running.")
        var resource: AgentWorkerId? = null
        fun cancelAuthentication() {
            val active = resource ?: return
            if (!login) return
            host.send(active, buildJsonObject { put("type", "cancel_auth"); put("requestId", id) }).handleFailure { }
        }
        try {
            val result = operations.withLock {
                val context = sessions.providerContext().getOrElse { return@withLock Result.Failure(it) }
                currentCoroutineContext().ensureActive()
                if (control.value.connection == ProviderConnectionStatus.Closed) return@withLock Result.Failure("Provider settings are closed.")
                query?.let { catalogs.reuseCachedQuery(context, it) }?.let { return@withLock Result.Success(it) }
                val version = catalogs.state.value.version
                val active = connect(context).getOrElse { return@withLock Result.Failure(it) }
                resource = active
                val response = CompletableDeferred<Result<JsonObject, String>>()
                val sourceId = synchronized(lock) {
                    if (connection !== active) return@withLock Result.Failure("Provider settings stopped.")
                    val sourceId = (control.value.connection as ProviderConnectionStatus.Connected).id
                    pendingResponse = response
                    control.update { it.copy(activeRequestId = id, authentication =
                        it.authentication?.let { auth -> if (auth.requestId == id) auth.copy(state = auth.state.copy(running = true)) else auth }) }
                    sourceId
                }
                val observation = interaction?.let { ui -> launch(start = CoroutineStart.UNDISPATCHED) {
                    control.map { it.authentication?.takeIf { auth -> auth.requestId == id }?.state }.filterNotNull()
                        .distinctUntilChanged().collectLatest { auth ->
                            ui.onStateChanged(auth)
                            val prompt = auth.prompt
                            if (prompt != null && auth.running && auth.submission == null) {
                                val answer = ui.requestAnswer(prompt)
                                val submission = Uuid.random().toString()
                                control.update { current ->
                                    val currentAuth = current.authentication
                                    if (currentAuth?.requestId != id || currentAuth.state.prompt?.id != prompt.id) current
                                    else current.copy(authentication = currentAuth.copy(state = currentAuth.state.copy(submission = submission)))
                                }
                                if (control.value.authentication?.state?.submission == submission) {
                                    val sent = send(active, buildJsonObject { put("type", "auth_response"); put("promptId", prompt.id); put("value", answer) }, caller)
                                    control.update { current ->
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
                    send(active, JsonObject(fields + mapOf("id" to JsonPrimitive(id), "type" to JsonPrimitive(type), "context" to appJson.encodeToJsonElement(context))), caller)
                        .handleFailure { return@withLock Result.Failure(it) }
                    val received = try { withTimeout((if (login) 600_000 else 60_000).milliseconds) { response.await() } }
                    catch (_: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); return@withLock Result.Failure("Provider operation timed out.") }
                        .getOrElse { return@withLock Result.Failure(it) }
                    if ((received["success"] as? JsonPrimitive)?.booleanOrNull != true) return@withLock Result.Failure((received["error"] as? JsonPrimitive)?.content ?: "Provider operation failed.")
                    captureResult("Provider operation failed.") { appJson.decodeFromJsonElement<ProviderCatalog>(received.getValue("data")) }.flatMap { catalog ->
                        synchronized(lock) {
                            caller.ensureActive()
                            catalogs.acceptReply(sourceId, context, query, catalog, version)
                        }
                    }
                } finally {
                    observation?.cancel()
                    synchronized(lock) {
                        pendingResponse = null
                        control.update { it.copy(activeRequestId = null) }
                    }
                }
            }
            if (result is Result.Failure) cancelAuthentication()
            result
        } catch (cancelled: CancellationException) {
            cancelAuthentication()
            throw cancelled
        } finally {
            control.update { it.copy(requests = it.requests - 1,
                authentication = it.authentication?.takeUnless { auth -> auth.requestId == id }) }
            interaction?.onStateChanged(ProviderAuthState())
        }
    }.also { state.first { it == providerWorkState(control.value) } }

    private fun send(worker: AgentWorkerId, command: JsonObject, requestJob: Job): Result<Unit, String> {
        requestJob.ensureActive()
        return host.send(worker, command)
    }

    private fun closeWorker(worker: AgentWorkerId) {
        host.close(worker)
        scope.launch { host.awaitClosed(worker).handleFailure { } }
    }

    fun close() {
        val stopped = synchronized(lock) {
            if (control.value.connection == ProviderConnectionStatus.Closed) return
            catalogs.markDisconnected("Provider settings are closed.")
            control.update { it.copy(connection = ProviderConnectionStatus.Closed) }
            (connection to pendingResponse).also { connection = null }
        }
        stopped.second?.complete(Result.Failure("Provider settings are closed."))
        stopped.first?.let(::closeWorker)
        scope.launch { state.first { !it.available }; scope.cancel() }
    }
}
