package com.zoffl.mybot.gateway.settings

import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AgentSessionId
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.AppVisibilityState
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

sealed interface ProviderGatewayEvent {
    data class Connected(val sourceId: String, val sequence: Long) : ProviderGatewayEvent
    data class Catalog(val sourceId: String, val value: ProviderCatalog, val sequence: Long) : ProviderGatewayEvent
    data class CatalogReply(val sourceId: String, val value: ProviderCatalog, val sequence: Long) : ProviderGatewayEvent
    data class LoginStarted(val requestId: String, val sequence: Long) : ProviderGatewayEvent
    data class Authentication(val requestId: String, val update: ProviderAuthUpdate, val sequence: Long) : ProviderGatewayEvent
    data class Disconnected(val sourceId: String, val message: String, val sequence: Long) : ProviderGatewayEvent
    data class Work(val working: Boolean, val available: Boolean, val sequence: Long) : ProviderGatewayEvent
}

data class ProviderGatewayReply(
    val sourceId: String,
    val context: ProviderContext,
    val catalog: ProviderCatalog,
    val stale: Boolean,
)

private sealed interface ProviderConnectionStatus {
    data object Disconnected : ProviderConnectionStatus
    data class Opening(val id: String) : ProviderConnectionStatus
    data class Connected(val id: String) : ProviderConnectionStatus
    data object Closed : ProviderConnectionStatus
}

private data class ProviderGatewayControlState(
    val connection: ProviderConnectionStatus = ProviderConnectionStatus.Disconnected,
    val requests: Int = 0,
    val activeRequestId: String? = null,
    val activeLoginId: String? = null,
    val refreshing: Boolean = false,
    val activityRevision: Long = 0L,
)

private val ProviderGatewayControlState.busy: Boolean
    get() = requests > 0

private data class IdleCandidate(val connectionId: String, val activityRevision: Long, val visibilityRevision: Long)

@OptIn(ExperimentalUuidApi::class, ExperimentalCoroutinesApi::class)
class ProviderGateway(
    private val deviceControl: AndroidDeviceControl,
    ioDispatcher: CoroutineDispatcher,
    private val host: ProviderHostGateway,
    private val sessions: ProjectChats,
    private val projectLock: ProjectLock,
    private val visibility: AppVisibility,
) {
    private class Connection(val id: String, val session: AgentSessionId, val owner: String)

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val operations = Mutex()
    private val lock = Any()
    private val control = MutableStateFlow(ProviderGatewayControlState())
    private val eventStream = MutableSharedFlow<ProviderGatewayEvent>(extraBufferCapacity = 256)
    val events: Flow<ProviderGatewayEvent> = eventStream.asSharedFlow()
    private var connection: Connection? = null
    private var pendingResponse: CompletableDeferred<Result<ProviderCatalog, String>>? = null
    private var catalogVersion = 0L
    private var eventSequence = 0L
    private var publishedWorking = false
    private var publishedAvailable = true

    init {
        combine(control, visibility.state, ::idleConnection)
            .distinctUntilChanged()
            .mapLatest { candidate ->
                if (candidate != null) {
                    delay(15.minutes)
                    currentCoroutineContext().ensureActive()
                    val released = synchronized(lock) {
                        if (idleConnection(control.value, visibility.state.value) != candidate) return@synchronized null
                        val active = connection ?: return@synchronized null
                        connection = null
                        control.update { it.copy(connection = ProviderConnectionStatus.Disconnected, refreshing = false) }
                        emitEvent { ProviderGatewayEvent.Disconnected(active.id, "Provider settings stopped.", it) }
                        active
                    }
                    released?.let(::closeSession)
                }
            }.buffer(0).launchIn(scope)
    }

    private fun idleConnection(worker: ProviderGatewayControlState, appVisibility: AppVisibilityState): IdleCandidate? =
        (worker.connection as? ProviderConnectionStatus.Connected)?.id
            ?.takeIf { !appVisibility.visible && !worker.busy && !worker.refreshing }
            ?.let { IdleCandidate(it, worker.activityRevision, appVisibility.revision) }

    fun eventSequence(): Long = synchronized(lock) { eventSequence }

    private fun emitEvent(build: (Long) -> ProviderGatewayEvent): Long {
        val next = ++eventSequence
        eventStream.tryEmit(build(next))
        return next
    }

    private fun publishWork() {
        val current = control.value
        val available = current.connection != ProviderConnectionStatus.Closed
        val working = available && current.busy
        if (working != publishedWorking || available != publishedAvailable) {
            publishedWorking = working
            publishedAvailable = available
            emitEvent { ProviderGatewayEvent.Work(working, available, it) }
        }
    }

    private fun admitRequest(): Boolean = synchronized(lock) {
        if (control.value.connection == ProviderConnectionStatus.Closed) return false
        control.update { it.copy(requests = it.requests + 1, activityRevision = it.activityRevision + 1) }
        publishWork()
        true
    }

    private fun releaseRequest() {
        synchronized(lock) {
            control.update { it.copy(requests = it.requests - 1) }
            publishWork()
        }
    }

    suspend fun resolveContext(): Result<ProviderContext, String> {
        currentCoroutineContext().ensureActive()
        if (!admitRequest()) return Result.Failure("Provider settings are closed.")
        try {
            return operations.withLock {
                val resolved = sessions.providerContext().getOrElse { return@withLock Result.Failure(it) }
                currentCoroutineContext().ensureActive()
                if (control.value.connection == ProviderConnectionStatus.Closed) return@withLock Result.Failure("Provider settings are closed.")
                Result.Success(resolved)
            }
        } finally {
            releaseRequest()
        }
    }

    suspend fun execute(
        operation: ProviderOperation,
        context: ProviderContext? = null,
        requestId: String = Uuid.random().toString(),
    ): Result<ProviderGatewayReply, String> = coroutineScope {
        currentCoroutineContext().ensureActive()
        val login = operation is ProviderOperation.Login
        val caller = currentCoroutineContext().job
        if (!admitRequest()) return@coroutineScope Result.Failure("Provider settings are closed.")
        try {
            operations.withLock {
                val resolvedContext = context ?: sessions.providerContext().getOrElse { return@withLock Result.Failure(it) }
                currentCoroutineContext().ensureActive()
                if (control.value.connection == ProviderConnectionStatus.Closed) return@withLock Result.Failure("Provider settings are closed.")
                val active = connect(resolvedContext).getOrElse { return@withLock Result.Failure(it) }
                val response = CompletableDeferred<Result<ProviderCatalog, String>>()
                val startVersion = synchronized(lock) {
                    if (connection !== active) return@withLock Result.Failure("Provider settings stopped.")
                    pendingResponse = response
                    control.update { it.copy(activeRequestId = requestId, activeLoginId = if (login) requestId else null) }
                    if (login) emitEvent { ProviderGatewayEvent.LoginStarted(requestId, it) }
                    catalogVersion
                }
                var sentLogin = false
                var succeeded = false
                try {
                    currentCoroutineContext().ensureActive()
                    host.send(active.session, ProviderCommand.Request(requestId, operation, resolvedContext))
                        .handleFailure { return@withLock Result.Failure(it) }
                    sentLogin = login
                    val catalog = try { withTimeout((if (login) 600_000 else 60_000).milliseconds) { response.await() } }
                    catch (_: TimeoutCancellationException) {
                        currentCoroutineContext().ensureActive()
                        return@withLock Result.Failure("Provider operation timed out.")
                    }.getOrElse { return@withLock Result.Failure(it) }
                    synchronized(lock) {
                        caller.ensureActive()
                        if (connection !== active) return@withLock Result.Failure("Provider settings stopped.")
                        val stale = catalogVersion != startVersion
                        if (!stale && operation !is ProviderOperation.Query) {
                            control.update { current ->
                                val revision = if (current.refreshing || catalog.refreshing) current.activityRevision + 1 else current.activityRevision
                                current.copy(refreshing = catalog.refreshing, activityRevision = revision)
                            }
                            emitEvent { ProviderGatewayEvent.CatalogReply(active.id, catalog, it) }
                        }
                        succeeded = true
                        Result.Success(ProviderGatewayReply(active.id, resolvedContext, catalog, stale))
                    }
                } finally {
                    if (sentLogin && !succeeded) host.send(active.session, ProviderCommand.CancelAuthentication(requestId)).handleFailure { }
                    synchronized(lock) {
                        pendingResponse = null
                        control.update { it.copy(activeRequestId = null, activeLoginId = null) }
                    }
                }
            }
        } finally {
            releaseRequest()
        }
    }

    fun answerAuthentication(promptId: String, answer: String): Result<Unit, String> {
        val active = synchronized(lock) { connection } ?: return Result.Failure("Provider settings stopped.")
        return host.send(active.session, ProviderCommand.AnswerAuthentication(promptId, answer))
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
            val resource = Connection(id, transport, registered)
            synchronized(lock) {
                if (control.value.connection != ProviderConnectionStatus.Opening(id)) return Result.Failure("Provider settings are closed.")
                connection = resource
                control.update { it.copy(connection = ProviderConnectionStatus.Connected(id), refreshing = false) }
                emitEvent { ProviderGatewayEvent.Connected(id, it) }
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
                    catalogVersion++
                    control.update { current ->
                        val revision = if (current.refreshing || event.value.refreshing) current.activityRevision + 1 else current.activityRevision
                        current.copy(refreshing = event.value.refreshing, activityRevision = revision)
                    }
                    emitEvent { ProviderGatewayEvent.Catalog(resource.id, event.value, it) }
                }
                is ProviderEvent.Reply -> {
                    if (event.id != control.value.activeRequestId) return
                    pendingResponse?.complete(event.result)
                }
                is ProviderEvent.Authentication -> {
                    if (event.requestId != control.value.activeLoginId) return
                    val update = event.update.getOrElse { disconnect(resource, it); return }
                    emitEvent { ProviderGatewayEvent.Authentication(event.requestId, update, it) }
                }
            }
        }
    }

    private fun disconnect(resource: Connection, message: String) {
        val response = synchronized(lock) {
            if (connection !== resource) return
            connection = null
            control.update { it.copy(connection = ProviderConnectionStatus.Disconnected, refreshing = false) }
            emitEvent { ProviderGatewayEvent.Disconnected(resource.id, message, it) }
            pendingResponse
        }
        response?.complete(Result.Failure(message))
        closeSession(resource)
    }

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
            val current = connection
            connection = null
            control.update { it.copy(connection = ProviderConnectionStatus.Closed, refreshing = false) }
            current?.let { active -> emitEvent { ProviderGatewayEvent.Disconnected(active.id, "Provider settings are closed.", it) } }
            publishWork()
            current to pendingResponse
        }
        stopped.second?.complete(Result.Failure("Provider settings are closed."))
        val closing = stopped.first?.let(::closeSession)
        scope.launch {
            closing?.join()
            scope.cancel()
        }
    }
}
