package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.ProviderIdleTimeout
import com.zoffl.mybot.gateway.settings.ProviderEvent
import com.zoffl.mybot.gateway.settings.ProviderOperation
import com.zoffl.mybot.gateway.settings.ProviderCommand
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.gateway.settings.ProviderHostGateway
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.gateway.runtime.AgentSessionId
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
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext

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
)

private val ProviderControlState.busy: Boolean
    get() = requests > 0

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
    private val host: ProviderHostGateway,
    private val idleTimeout: ProviderIdleTimeout,
    private val sessions: ProjectChats,
    private val projectLock: ProjectLock,
) {
    private class Connection(val session: AgentSessionId, val owner: String)

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val operations = Mutex()
    private val lock = Any()
    private val control = MutableStateFlow(ProviderControlState())
    val state: StateFlow<ProviderWorkState> = control.map(::providerWorkState).stateIn(scope, SharingStarted.Eagerly, providerWorkState(control.value))
    private var connection: Connection? = null
    private var pendingResponse: CompletableDeferred<Result<ProviderCatalog, String>>? = null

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
                released?.let(::closeSession)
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

    private suspend fun connect(requestContext: ProviderContext): Result<Connection, String> {
        val id = Uuid.random().toString()
        synchronized(lock) {
            if (control.value.connection == ProviderConnectionStatus.Closed) return Result.Failure("Provider settings are closed.")
            connection?.let { return Result.Success(it) }
            control.update { it.copy(connection = ProviderConnectionStatus.Opening(id)) }
        }
        var owner: String? = null
        var acquired: AgentSessionId? = null
        var installed = false
        try {
            val registered = deviceControl.register(DisplayPolicy.VirtualOnly, requestContext.cwd)
            owner = registered
            val transport = withContext(NonCancellable) {
                val reservation = projectLock.reserveProjectChange().getOrElse { return@withContext Result.Failure(it) }
                try {
                    host.open(id, requestContext.cwd, registered, DisplayPolicy.VirtualOnly).also { if (it is Result.Success) acquired = it.value }
                } finally {
                    projectLock.releaseProjectChange(reservation)
                }
            }.getOrElse { currentCoroutineContext().ensureActive(); return Result.Failure(it) }
            currentCoroutineContext().ensureActive()
            val resource = Connection(transport, registered)
            synchronized(lock) {
                if (control.value.connection != ProviderConnectionStatus.Opening(id)) return Result.Failure("Provider settings are closed.")
                catalogs.setActiveSource(id)
                connection = resource
                control.update { it.copy(connection = ProviderConnectionStatus.Connected(id)) }
                installed = true
            }
            scope.launch {
                try {
                    host.events(transport).collect { event ->
                        when (event) {
                            is Result.Failure -> disconnect(resource, event.error)
                            is Result.Success -> receive(resource, event.value)
                        }
                    }
                    disconnect(resource, "Provider settings stopped.")
                } catch (cancelled: CancellationException) {
                    disconnect(resource, "Provider settings stopped.")
                    throw cancelled
                } catch (error: Exception) {
                    disconnect(resource, error.message ?: "Provider settings stopped.")
                }
            }
            return Result.Success(resource)
        } finally {
            releaseUninstalledConnection(id, installed, acquired, owner)
        }
    }

    private suspend fun releaseUninstalledConnection(id: String, installed: Boolean, acquired: AgentSessionId?, owner: String?) {
        if (installed) return
        control.update { current ->
            if (current.connection == ProviderConnectionStatus.Opening(id)) current.copy(connection = ProviderConnectionStatus.Disconnected) else current
        }
        acquired?.let(host::close)
        awaitAndUnregister(acquired, owner)
    }

    private fun receive(resource: Connection, event: ProviderEvent) {
        synchronized(lock) {
            if (connection !== resource) return
            when (event) {
                is ProviderEvent.Catalog -> {
                    if (catalogs.state.value.catalog?.refreshing == true || event.value.refreshing) {
                        control.update { it.copy(activityRevision = it.activityRevision + 1) }
                    }
                    catalogs.publish(event.value)
                }
                is ProviderEvent.Reply -> {
                    if (event.id != control.value.activeRequestId) return
                    pendingResponse?.complete(event.result)
                }
                is ProviderEvent.Authentication -> {
                    val auth = control.value.authentication
                    if (auth?.requestId != event.requestId || !auth.state.running) return
                    val update = event.update.getOrElse { disconnect(resource, it); return }
                    control.update { current ->
                        val active = current.authentication
                        if (active?.requestId != event.requestId || !active.state.running) current
                        else current.copy(authentication = active.copy(state = active.state.receive(update)))
                    }
                }
            }
        }
    }

    private fun disconnect(resource: Connection, message: String) {
        val response = synchronized(lock) {
            if (connection !== resource) return
            connection = null
            catalogs.markDisconnected(message)
            control.update { it.copy(connection = ProviderConnectionStatus.Disconnected,
                authentication = it.authentication?.let { auth -> auth.copy(state = auth.state.copy(running = false, prompt = null)) }) }
            pendingResponse
        }
        response?.complete(Result.Failure(message))
        closeSession(resource)
    }

    suspend fun execute(
        operation: ProviderOperation,
        interaction: AuthenticationInteraction? = null,
    ): Result<ProviderCatalog, String> = coroutineScope {
        currentCoroutineContext().ensureActive()
        val id = Uuid.random().toString()
        val login = operation is ProviderOperation.Login
        val query = (operation as? ProviderOperation.Query)?.query
        val caller = currentCoroutineContext().job
        val admitted = control.getAndUpdate { current ->
            if (current.connection == ProviderConnectionStatus.Closed || login && current.authentication != null) current
            else current.copy(requests = current.requests + 1, activityRevision = current.activityRevision + 1,
                authentication = if (login) ProviderAuthenticationState(id) else current.authentication)
        }
        if (admitted.connection == ProviderConnectionStatus.Closed) return@coroutineScope Result.Failure("Provider settings are closed.")
        if (login && admitted.authentication != null) return@coroutineScope Result.Failure("Authentication is already running.")
        var resource: Connection? = null
        fun cancelAuthentication() {
            val active = resource ?: return
            if (!login) return
            host.send(active.session, ProviderCommand.CancelAuthentication(id)).handleFailure { }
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
                val response = CompletableDeferred<Result<ProviderCatalog, String>>()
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
                                    caller.ensureActive()
                                    val sent = host.send(active.session, ProviderCommand.AnswerAuthentication(prompt.id, answer))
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
                    host.send(active.session, ProviderCommand.Request(id, operation, context))
                        .handleFailure { return@withLock Result.Failure(it) }
                    val catalog = try { withTimeout((if (login) 600_000 else 60_000).milliseconds) { response.await() } }
                    catch (_: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); return@withLock Result.Failure("Provider operation timed out.") }
                        .getOrElse { return@withLock Result.Failure(it) }
                    synchronized(lock) {
                        caller.ensureActive()
                        catalogs.acceptReply(sourceId, context, query, catalog, version)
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

    private suspend fun awaitAndUnregister(session: AgentSessionId?, owner: String?) = withContext(NonCancellable) {
        session?.let { host.awaitClosed(it).handleFailure { } }
        owner?.let { captureResult("Could not release device control.") { deviceControl.unregister(it).join() } }
    }

    private fun closeSession(connection: Connection): Job {
        host.close(connection.session)
        return scope.launch { awaitAndUnregister(connection.session, connection.owner) }
    }

    fun close() {
        val stopped = synchronized(lock) {
            if (control.value.connection == ProviderConnectionStatus.Closed) return
            catalogs.markDisconnected("Provider settings are closed.")
            control.update { it.copy(connection = ProviderConnectionStatus.Closed) }
            (connection to pendingResponse).also { connection = null }
        }
        stopped.second?.complete(Result.Failure("Provider settings are closed."))
        val closing = stopped.first?.let(::closeSession)
        scope.launch {
            closing?.join()
            state.first { !it.available }
            scope.cancel()
        }
    }
}
