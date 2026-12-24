package com.zoffl.mybot.stateful.settings

import android.util.Log
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderHostEvent
import com.zoffl.mybot.gateway.settings.ProviderHostGateway
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.AppVisibilityState
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private data class CachedProviderQuery(val context: ProviderContext, val query: ProviderQuery, val catalog: ProviderCatalog)

private data class CoordinatorInternals(
    val available: Boolean = true,
    val activeOwner: String? = null,
    val inFlightRequests: Set<String> = emptySet(),
    val content: ProviderCoordinatorCatalog = ProviderCoordinatorCatalog.Unloaded(),
    val catalogVersion: Long = 0L,
    val queries: List<CachedProviderQuery> = emptyList(),
    val connectionEpoch: Long = 0L,
    val activityRevision: Long = 0L,
)

private data class IdleDisconnectKey(val epoch: Long, val activityRevision: Long, val visibilityRevision: Long)

private fun toPublicState(internals: CoordinatorInternals): ProviderCoordinatorState =
    if (!internals.available) ProviderCoordinatorState.Closed
    else ProviderCoordinatorState.Active(internals.activeOwner != null, internals.inFlightRequests.isNotEmpty(), internals.content)

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class DerivedCoordinatorStateFlow(private val source: StateFlow<CoordinatorInternals>) : StateFlow<ProviderCoordinatorState> {
    override val value: ProviderCoordinatorState get() = toPublicState(source.value)
    override val replayCache: List<ProviderCoordinatorState> get() = listOf(value)
    override suspend fun collect(collector: FlowCollector<ProviderCoordinatorState>): Nothing {
        source.map(::toPublicState).distinctUntilChanged().collect(collector)
        awaitCancellation()
    }
}

private fun computeIdleDisconnectKey(internals: CoordinatorInternals, visibility: AppVisibilityState): IdleDisconnectKey? =
    if (internals.available && internals.activeOwner != null && !visibility.visible && internals.inFlightRequests.isEmpty() && internals.content.catalogOrNull()?.refreshing != true) {
        IdleDisconnectKey(internals.connectionEpoch, internals.activityRevision, visibility.revision)
    } else null

private fun catalogContentChanged(previous: ProviderCatalog?, next: ProviderCatalog?): Boolean =
    previous?.copy(refreshing = false, refreshError = null) != next?.copy(refreshing = false, refreshError = null)

private fun applyCatalogUpdate(current: CoordinatorInternals, fetched: ProviderCatalog, incrementVersion: Boolean): CoordinatorInternals {
    val previousCatalog = current.content.catalogOrNull()
    val nextRev = if (previousCatalog?.refreshing == true || fetched.refreshing) current.activityRevision + 1 else current.activityRevision
    val clearedQueries = if (catalogContentChanged(previousCatalog, fetched)) emptyList() else current.queries
    val nextVersion = if (incrementVersion) current.catalogVersion + 1 else current.catalogVersion
    return current.copy(content = ProviderCoordinatorCatalog.Loaded(fetched), catalogVersion = nextVersion, queries = clearedQueries, activityRevision = nextRev)
}

private fun clearLoadedRefreshError(current: CoordinatorInternals): CoordinatorInternals {
    if (!current.available) return current
    val catalog = current.content.catalogOrNull() ?: return current
    return if (catalog.refreshError == null) current
    else current.copy(content = ProviderCoordinatorCatalog.Loaded(catalog.copy(refreshError = null)))
}

private fun applyRefreshFailure(current: CoordinatorInternals, error: String): CoordinatorInternals = when (val c = current.content) {
    is ProviderCoordinatorCatalog.Loaded -> current.copy(
        content = ProviderCoordinatorCatalog.Loaded(c.catalog.copy(refreshing = false, refreshError = error.takeIf(String::isNotBlank))),
    )
    is ProviderCoordinatorCatalog.Unloaded -> current.copy(content = ProviderCoordinatorCatalog.Unloaded(error = error))
}

class ProviderSessionCoordinator(
    private val deviceControl: AndroidDeviceControl,
    dispatchers: AppDispatchers,
    private val host: ProviderHostGateway,
    private val sessions: ProjectChats,
    private val projectLock: ProjectLock,
    private val visibility: AppVisibility,
) {
    private class ActiveLoad(val job: Job) {
        @Volatile var result: Result<Unit, String>? = null
        @Volatile var cancelled: CancellationException? = null
    }

    private val exceptionHandler = CoroutineExceptionHandler { _, error ->
        Log.e("ProviderCoordinator", "Unexpected provider coordinator failure.", error)
    }
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io + exceptionHandler)
    private val operations = Mutex()
    private val loadLock = Any()
    private val cleanupLock = Any()
    private var activeLoad: ActiveLoad? = null
    private val cleanupJobs = mutableSetOf<Job>()
    private val internals = MutableStateFlow(CoordinatorInternals())
    val state: StateFlow<ProviderCoordinatorState> = DerivedCoordinatorStateFlow(internals)
    private val mutableAuthEvents = MutableSharedFlow<ProviderAuthEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val authEvents: Flow<ProviderAuthEvent> = mutableAuthEvents.asSharedFlow()
    private val eventsJob: Job
    private val idleJob: Job

    init {
        eventsJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            host.events.collect { event ->
                when (event) {
                    is ProviderHostEvent.Catalog -> applyCatalogEvent(event.value)
                    is ProviderHostEvent.Auth -> mutableAuthEvents.tryEmit(ProviderAuthEvent(event.requestId, event.update))
                    is ProviderHostEvent.Disconnected -> handleDisconnected(event.message)
                }
            }
        }
        idleJob = scope.launch {
            combine(internals, visibility.state, ::computeIdleDisconnectKey).distinctUntilChanged().collectLatest { key ->
                if (key != null) scheduleIdleDisconnect(key)
            }
        }
    }

    private fun applyCatalogEvent(fetched: ProviderCatalog) {
        internals.update { current ->
            if (!current.available) current else applyCatalogUpdate(current, fetched, incrementVersion = true)
        }
    }

    private suspend fun scheduleIdleDisconnect(key: IdleDisconnectKey) {
        delay(15.minutes)
        currentCoroutineContext().ensureActive()
        operations.withLock {
            if (computeIdleDisconnectKey(internals.value, visibility.state.value) == key) {
                disconnectLocked("Provider settings stopped.")
            }
        }
    }

    suspend fun load(): Result<Unit, String> {
        val pending = acquireActiveLoad().getOrElse { return Result.Failure(it) } ?: return Result.Success(Unit)
        pending.job.start()
        return awaitActiveLoad(pending)
    }

    private fun acquireActiveLoad(): Result<ActiveLoad?, String> = synchronized(loadLock) {
        val current = internals.value
        if (!current.available) return Result.Failure("Provider settings are closed.")
        if (current.content is ProviderCoordinatorCatalog.Loaded) return Result.Success(null)
        val existing = activeLoad
        if (existing != null && !existing.job.isCompleted && !existing.job.isCancelled) return Result.Success(existing)
        lateinit var created: ActiveLoad
        val job = scope.launch(start = CoroutineStart.LAZY) { executeCatalogLoad(created) }
        created = ActiveLoad(job)
        activeLoad = created
        Result.Success(created)
    }

    private suspend fun executeCatalogLoad(load: ActiveLoad) {
        try {
            val result = captureResult({ it.message.orEmpty() }) { getCatalog() }.flatMap { it.map { } }
            internals.update { current ->
                if (!current.available || current.content is ProviderCoordinatorCatalog.Loaded) current
                else when (result) {
                    is Result.Success -> current.copy(content = ProviderCoordinatorCatalog.Unloaded(error = null))
                    is Result.Failure -> current.copy(content = ProviderCoordinatorCatalog.Unloaded(error = result.error))
                }
            }
            load.result = result
        } catch (cancelled: CancellationException) {
            load.cancelled = cancelled
            throw cancelled
        } finally {
            synchronized(loadLock) {
                if (activeLoad === load) activeLoad = null
            }
        }
    }

    private suspend fun awaitActiveLoad(pending: ActiveLoad): Result<Unit, String> = try {
        coroutineScope {
            pending.job.join()
            val cause = pending.cancelled
            if (internals.value.available && cause != null) {
                cancel(cause)
                ensureActive()
            }
        }
        if (!internals.value.available) Result.Failure("Provider settings are closed.")
        else pending.result ?: Result.Failure("Provider settings are closed.")
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        if (!internals.value.available) Result.Failure("Provider settings are closed.")
        else throw cancelled
    }

    suspend fun getCatalog(): Result<ProviderCatalog, String> = runCatalogOperation { ctx -> host.getCatalog(ctx) }
    suspend fun refreshCatalog(): Result<ProviderCatalog, String> = withRequestTracking {
        operations.withLock { runRefreshCatalogLocked() }
    }
    suspend fun setDefault(model: ModelRef): Result<ProviderCatalog, String> = runCatalogOperation { ctx -> host.setDefault(ctx, model) }
    suspend fun setEffort(model: ModelRef, level: String): Result<ProviderCatalog, String> = runCatalogOperation { ctx -> host.setEffort(ctx, model, level) }
    suspend fun login(provider: String, method: String, draftId: String?, sessionToken: String = UUID.randomUUID().toString()): Result<ProviderCatalog, String> =
        runCatalogOperation { ctx -> host.login(ctx, provider, method, draftId, sessionToken) }
    suspend fun saveProvider(draftId: String): Result<ProviderCatalog, String> = runCatalogOperation { ctx -> host.saveProvider(ctx, draftId) }
    suspend fun discardProvider(draftId: String): Result<ProviderCatalog, String> = runCatalogOperation { ctx -> host.discardProvider(ctx, draftId) }

    suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> = withRequestTracking {
        operations.withLock { runQueryLocked(query) }
    }

    private suspend fun runQueryLocked(query: ProviderQuery): Result<ProviderCatalog, String> {
        val context = loadAvailableContext().getOrElse { return Result.Failure(it) }
        val cached = reuseCachedQuery(context, query)
        if (cached != null) return Result.Success(cached)
        return fetchAndCacheQueryLocked(context, query)
    }

    private suspend fun loadAvailableContext(): Result<ProviderContext, String> {
        if (!internals.value.available) return Result.Failure("Provider settings are closed.")
        val context = sessions.providerContext().getOrElse { return Result.Failure(it) }
        currentCoroutineContext().ensureActive()
        if (!internals.value.available) return Result.Failure("Provider settings are closed.")
        return Result.Success(context)
    }

    private suspend fun fetchAndCacheQueryLocked(
        context: ProviderContext,
        query: ProviderQuery,
    ): Result<ProviderCatalog, String> {
        val epoch = ensureConnectedLocked(context).getOrElse { return Result.Failure(it) }
        val startVersion = internals.value.catalogVersion
        val fetched = host.queryCatalog(context, query).getOrElse { return Result.Failure(it) }
        val applied = internals.updateAndGet { current ->
            if (!isConnectionActive(current, epoch) || current.catalogVersion != startVersion) {
                current
            } else {
                val next = (current.queries.filterNot { it.context == context && it.query == query } +
                    CachedProviderQuery(context, query, fetched)).takeLast(32)
                current.copy(queries = next)
            }
        }
        if (!isConnectionActive(applied, epoch)) return Result.Failure("Provider settings stopped.")
        val live = applied.content.catalogOrNull()
        return Result.Success(if (live != null) fetched.copy(refreshing = live.refreshing, refreshError = live.refreshError) else fetched)
    }

    private fun isConnectionActive(snapshot: CoordinatorInternals, epoch: Long): Boolean =
        snapshot.available && snapshot.activeOwner != null && snapshot.connectionEpoch == epoch

    fun answerAuthentication(answer: String, sessionToken: String? = null, promptId: String? = null): Result<Unit, String> =
        host.answerAuthentication(answer, sessionToken, promptId)

    fun close() {
        val previous = internals.getAndUpdate { it.copy(available = false, queries = emptyList()) }
        if (!previous.available) return
        eventsJob.cancel()
        idleJob.cancel()
        synchronized(loadLock) { activeLoad?.job }?.cancel()
        scope.launch {
            try {
                host.close().handleFailure { Log.w("ProviderCoordinator", it) }
                operations.withLock {
                    disconnectLocked("Provider settings are closed.")
                }
                eventsJob.join()
                idleJob.join()
                drainCleanupJobs()
            } finally {
                scope.cancel()
            }
        }
    }

    private fun reuseCachedQuery(context: ProviderContext, query: ProviderQuery): ProviderCatalog? {
        val snapshot = internals.getAndUpdate { current ->
            if (!current.available) return@getAndUpdate current
            val cached = current.queries.firstOrNull { it.context == context && it.query == query } ?: return@getAndUpdate current
            current.copy(queries = current.queries.filterNot { it == cached } + cached)
        }
        if (!snapshot.available) return null
        val cached = snapshot.queries.firstOrNull { it.context == context && it.query == query } ?: return null
        val live = snapshot.content.catalogOrNull()
        return if (live != null) cached.catalog.copy(refreshing = live.refreshing, refreshError = live.refreshError) else cached.catalog
    }

    private suspend fun runRefreshCatalogLocked(): Result<ProviderCatalog, String> {
        val initial = internals.updateAndGet(::clearLoadedRefreshError)
        val context = loadAvailableContext().getOrElse { error ->
            return failRefresh(error) { it.available && it.catalogVersion == initial.catalogVersion }
        }
        val epoch = ensureConnectedLocked(context).getOrElse { error ->
            return failRefresh(error) {
                it.available && it.catalogVersion == initial.catalogVersion && it.activeOwner == null &&
                    it.content.catalogOrNull()?.refreshError == null
            }
        }
        val startVersion = internals.value.catalogVersion
        val fetched = host.refreshCatalog(context).getOrElse { error ->
            val connected = host.isConnected()
            return failRefresh(error) { current ->
                current.available && current.catalogVersion == startVersion &&
                    ((connected && isConnectionActive(current, epoch)) || current.content is ProviderCoordinatorCatalog.Unloaded)
            }
        }
        val applied = internals.updateAndGet { current ->
            if (isConnectionActive(current, epoch) && current.catalogVersion == startVersion) applyCatalogUpdate(current, fetched, false) else current
        }
        if (!isConnectionActive(applied, epoch)) return Result.Failure("Provider settings stopped.")
        return Result.Success(fetched)
    }

    private fun failRefresh(error: String, shouldApply: (CoordinatorInternals) -> Boolean): Result<ProviderCatalog, String> {
        internals.update { current -> if (shouldApply(current)) applyRefreshFailure(current, error) else current }
        return Result.Failure(error)
    }

    private suspend fun runCatalogOperation(action: suspend (ProviderContext) -> Result<ProviderCatalog, String>): Result<ProviderCatalog, String> =
        withRequestTracking { operations.withLock { runCatalogOperationLocked(action) } }

    private suspend fun runCatalogOperationLocked(action: suspend (ProviderContext) -> Result<ProviderCatalog, String>): Result<ProviderCatalog, String> {
        val context = loadAvailableContext().getOrElse { return Result.Failure(it) }
        val epoch = ensureConnectedLocked(context).getOrElse { return Result.Failure(it) }
        val startVersion = internals.value.catalogVersion
        val fetched = action(context).getOrElse { return Result.Failure(it) }
        val applied = internals.updateAndGet { current ->
            if (isConnectionActive(current, epoch) && current.catalogVersion == startVersion) applyCatalogUpdate(current, fetched, false) else current
        }
        if (!isConnectionActive(applied, epoch)) return Result.Failure("Provider settings stopped.")
        return Result.Success(fetched)
    }

    private suspend fun ensureConnectedLocked(context: ProviderContext): Result<Long, String> {
        val current = internals.value
        if (!current.available) return Result.Failure("Provider settings are closed.")
        if (current.activeOwner != null && host.isConnected()) return Result.Success(current.connectionEpoch)
        if (current.activeOwner != null || host.isConnected()) disconnectLocked("Provider settings stopped.")
        return openHostConnectionLocked(context)
    }

    private suspend fun openHostConnectionLocked(context: ProviderContext): Result<Long, String> {
        val owner = deviceControl.register(DisplayPolicy.VirtualOnly, context.cwd)
        var connected = false
        return try {
            val result = connectAndMarkActive(context, owner)
            if (result is Result.Success) connected = true
            result
        } finally {
            if (!connected) cleanupFailedConnection(owner)
        }
    }

    private suspend fun connectAndMarkActive(context: ProviderContext, owner: String): Result<Long, String> {
        connectHostUnderLock(context.cwd, owner).handleFailure {
            currentCoroutineContext().ensureActive()
            return Result.Failure(it)
        }
        currentCoroutineContext().ensureActive()
        if (!host.isConnected()) return Result.Failure("Provider settings stopped.")
        val snapshot = internals.updateAndGet { current ->
            if (!current.available) current
            else current.copy(connectionEpoch = current.connectionEpoch + 1, activeOwner = owner)
        }
        if (!snapshot.available || snapshot.activeOwner != owner) return Result.Failure("Provider settings stopped.")
        if (!host.isConnected()) {
            detachState("Provider settings stopped.")
            return Result.Failure("Provider settings stopped.")
        }
        return Result.Success(snapshot.connectionEpoch)
    }

    private suspend fun connectHostUnderLock(cwd: String, owner: String): Result<*, String> {
        val reservation = projectLock.reserveProjectChange().getOrElse { return Result.Failure(it) }
        return try {
            host.connect(cwd, owner, DisplayPolicy.VirtualOnly)
        } finally {
            withContext(NonCancellable) { projectLock.releaseProjectChange(reservation) }
        }
    }

    private suspend fun cleanupFailedConnection(owner: String) {
        withContext(NonCancellable) {
            host.disconnect().handleFailure { }
            unregisterOwner(owner)
        }
    }

    private suspend fun disconnectLocked(message: String) {
        val owner = detachState(message)
        withContext(NonCancellable) {
            host.disconnect().handleFailure { }
            owner?.let { unregisterOwner(it) }
        }
    }

    private fun handleDisconnected(message: String) {
        if (host.isConnected()) return
        val owner = detachState(message)
        owner?.let(::launchUnregister)
    }

    private fun launchUnregister(owner: String) {
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                withContext(NonCancellable) { unregisterOwner(owner) }
            } finally {
                synchronized(cleanupLock) { cleanupJobs.remove(job) }
            }
        }
        synchronized(cleanupLock) { cleanupJobs.add(job) }
        job.start()
    }

    private suspend fun unregisterOwner(owner: String) {
        captureResult("Unregister provider device owner.") { deviceControl.unregister(owner) }.handleFailure { }
    }

    private suspend fun drainCleanupJobs() {
        while (true) {
            val pending = synchronized(cleanupLock) { cleanupJobs.toList() }
            if (pending.isEmpty()) return
            pending.forEach { it.join() }
        }
    }

    private fun detachState(message: String): String? = internals.getAndUpdate { current ->
        val cat = current.content.catalogOrNull()
        val nextCatalog = cat?.copy(refreshing = false, refreshError = if (cat.refreshing) message else cat.refreshError, connectedDraftId = null)
        val clearedQueries = if (catalogContentChanged(cat, nextCatalog)) emptyList() else current.queries
        current.copy(
            connectionEpoch = current.connectionEpoch + 1,
            activeOwner = null,
            content = if (nextCatalog != null) ProviderCoordinatorCatalog.Loaded(nextCatalog) else current.content,
            queries = clearedQueries,
        )
    }.activeOwner

    private suspend fun <T> withRequestTracking(block: suspend () -> Result<T, String>): Result<T, String> {
        currentCoroutineContext().ensureActive()
        val requestId = UUID.randomUUID().toString()
        val accepted = internals.updateAndGet { current ->
            if (!current.available) current
            else current.copy(inFlightRequests = current.inFlightRequests + requestId, activityRevision = current.activityRevision + 1)
        }
        if (requestId !in accepted.inFlightRequests) return Result.Failure("Provider settings are closed.")
        return try {
            block()
        } finally {
            internals.update { it.copy(inFlightRequests = it.inFlightRequests - requestId) }
        }
    }
}
