package com.zoffl.mybot.stateful.settings

import android.util.Log
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderAuthUpdate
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
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class CachedProviderQuery(
    val context: ProviderContext,
    val query: ProviderQuery,
    val catalog: ProviderCatalog,
)

data class ProviderCoordinatorState(
    val available: Boolean = true,
    val connected: Boolean = false,
    val working: Boolean = false,
    val catalog: ProviderCatalog? = null,
    val catalogVersion: Long = 0L,
    val loadError: String? = null,
    val queries: List<CachedProviderQuery> = emptyList(),
    val connectionEpoch: Long = 0L,
    val refreshing: Boolean = false,
    val activityRevision: Long = 0L,
    val activeOwner: String? = null,
    val inFlightRequests: Set<String> = emptySet(),
    val appVisible: Boolean = false,
    val visibilityRevision: Long = 0L,
)

private data class IdleDisconnectKey(val epoch: Long, val activityRevision: Long, val visibilityRevision: Long)

private fun catalogContentChanged(previous: ProviderCatalog?, next: ProviderCatalog?): Boolean =
    previous?.copy(refreshing = false, refreshError = null) != next?.copy(refreshing = false, refreshError = null)

private fun applyVisibility(current: ProviderCoordinatorState, visibility: AppVisibilityState): ProviderCoordinatorState =
    current.copy(appVisible = visibility.visible, visibilityRevision = visibility.revision)

class ProviderSessionCoordinator(
    private val deviceControl: AndroidDeviceControl,
    dispatchers: AppDispatchers,
    private val host: ProviderHostGateway,
    private val sessions: ProjectChats,
    private val projectLock: ProjectLock,
    visibility: AppVisibility,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val stateScope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private val operations = Mutex()
    private val stateful: Stateful<ProviderCoordinatorState> = stateful(
        scope = stateScope,
        initial = applyVisibility(ProviderCoordinatorState(), visibility.state.value),
        reduce = { vis -> applyVisibility(this, vis) },
        combined = visibility.state,
    )
    val state: StateFlow<ProviderCoordinatorState> = stateful.state
    private val mutableAuthEvents = MutableSharedFlow<ProviderAuthUpdate>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val authEvents: Flow<ProviderAuthUpdate> = mutableAuthEvents.asSharedFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            host.events.collect { event ->
                when (event) {
                    is ProviderHostEvent.Catalog -> stateful.update {
                        if (!available) this else applyCatalogUpdate(this, event.value, incrementVersion = true)
                    }
                    is ProviderHostEvent.Auth -> mutableAuthEvents.tryEmit(event.update)
                    is ProviderHostEvent.Disconnected -> handleDisconnected(event.message)
                }
            }
        }
        scope.launch {
            state.map { idleDisconnectKey(it) }.distinctUntilChanged().collectLatest { key ->
                if (key != null) scheduleIdleDisconnect(key)
            }
        }
    }

    private fun idleDisconnectKey(coord: ProviderCoordinatorState): IdleDisconnectKey? =
        if (isIdleForDisconnect(coord)) {
            IdleDisconnectKey(coord.connectionEpoch, coord.activityRevision, coord.visibilityRevision)
        } else {
            null
        }

    private fun isIdleForDisconnect(coord: ProviderCoordinatorState): Boolean =
        coord.available && coord.connected && isInactiveInBackground(coord)

    private fun isInactiveInBackground(coord: ProviderCoordinatorState): Boolean =
        !coord.appVisible && !coord.working && !coord.refreshing

    private suspend fun scheduleIdleDisconnect(key: IdleDisconnectKey) {
        delay(15.minutes)
        currentCoroutineContext().ensureActive()
        operations.withLock {
            if (idleDisconnectKey(state.value) == key) disconnectLocked("Provider settings stopped.")
        }
    }

    suspend fun getCatalog(): Result<ProviderCatalog, String> = runCatalogOperation { ctx -> host.getCatalog(ctx) }
    suspend fun refreshCatalog(): Result<ProviderCatalog, String> = runCatalogOperation { ctx -> host.refreshCatalog(ctx) }
    suspend fun setDefault(model: ModelRef): Result<ProviderCatalog, String> = runCatalogOperation { ctx -> host.setDefault(ctx, model) }
    suspend fun setEffort(model: ModelRef, level: String): Result<ProviderCatalog, String> = runCatalogOperation { ctx -> host.setEffort(ctx, model, level) }
    suspend fun login(provider: String, method: String, draftId: String?): Result<ProviderCatalog, String> =
        runCatalogOperation { ctx -> host.login(ctx, provider, method, draftId) }
    suspend fun saveProvider(draftId: String): Result<ProviderCatalog, String> = runCatalogOperation { ctx -> host.saveProvider(ctx, draftId) }
    suspend fun discardProvider(draftId: String): Result<ProviderCatalog, String> = runCatalogOperation { ctx -> host.discardProvider(ctx, draftId) }

    fun recordLoadResult(result: Result<Unit, String>) {
        stateful.update {
            if (!available) this
            else when (result) {
                is Result.Success -> copy(loadError = null)
                is Result.Failure -> copy(loadError = if (catalog == null) result.error else null)
            }
        }
    }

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
        if (!state.value.available) return Result.Failure("Provider settings are closed.")
        val context = sessions.providerContext().getOrElse { return Result.Failure(it) }
        currentCoroutineContext().ensureActive()
        if (!state.value.available) return Result.Failure("Provider settings are closed.")
        return Result.Success(context)
    }

    private suspend fun fetchAndCacheQueryLocked(
        context: ProviderContext,
        query: ProviderQuery,
    ): Result<ProviderCatalog, String> {
        val epoch = ensureConnectedLocked(context).getOrElse { return Result.Failure(it) }
        val startVersion = state.value.catalogVersion
        val fetched = host.queryCatalog(context, query).getOrElse { return Result.Failure(it) }
        val now = state.value
        if (!isConnectionActive(now, epoch)) return Result.Failure("Provider settings stopped.")
        cacheIfUnchanged(now, context, query, fetched, startVersion)
        return Result.Success(fetched)
    }

    private fun isConnectionActive(snapshot: ProviderCoordinatorState, epoch: Long): Boolean =
        snapshot.available && snapshot.connected && snapshot.connectionEpoch == epoch

    private fun cacheIfUnchanged(
        snapshot: ProviderCoordinatorState,
        context: ProviderContext,
        query: ProviderQuery,
        fetched: ProviderCatalog,
        startVersion: Long,
    ) {
        if (snapshot.catalogVersion == startVersion) cacheQuery(context, query, fetched, startVersion)
    }

    fun answerAuthentication(answer: String): Result<Unit, String> = host.answerAuthentication(answer)

    fun beginClose() {
        stateful.update { copy(available = false, refreshing = false, working = false) }
    }

    suspend fun close() {
        beginClose()
        operations.withLock {
            disconnectLocked("Provider settings are closed.")
            host.close().handleFailure { Log.w("ProviderCoordinator", it) }
        }
        scope.cancel()
        stateScope.cancel()
    }

    private fun reuseCachedQuery(context: ProviderContext, query: ProviderQuery): ProviderCatalog? {
        val snapshot = state.value
        val cached = findCachedQuery(snapshot.queries, context, query) ?: return null
        promoteCachedQuery(cached)
        return overlayRefreshState(cached.catalog, snapshot.catalog)
    }

    private fun findCachedQuery(
        queries: List<CachedProviderQuery>,
        context: ProviderContext,
        query: ProviderQuery,
    ): CachedProviderQuery? = queries.firstOrNull { it.context == context && it.query == query }

    private fun promoteCachedQuery(cached: CachedProviderQuery) {
        stateful.update {
            if (cached in queries) copy(queries = queries.filterNot { it == cached } + cached) else this
        }
    }

    private fun overlayRefreshState(cached: ProviderCatalog, latest: ProviderCatalog?): ProviderCatalog =
        cached.copy(
            refreshing = latest?.refreshing == true,
            refreshError = latest?.refreshError,
        )

    private fun cacheQuery(context: ProviderContext, query: ProviderQuery, catalog: ProviderCatalog, version: Long) {
        stateful.update {
            if (catalogVersion != version) return@update this
            val next = (queries.filterNot { it.context == context && it.query == query } +
                CachedProviderQuery(context, query, catalog)).takeLast(32)
            copy(queries = next)
        }
    }

    private suspend fun runCatalogOperation(action: suspend (ProviderContext) -> Result<ProviderCatalog, String>): Result<ProviderCatalog, String> =
        withRequestTracking {
            operations.withLock { runCatalogOperationLocked(action) }
        }

    private suspend fun runCatalogOperationLocked(
        action: suspend (ProviderContext) -> Result<ProviderCatalog, String>,
    ): Result<ProviderCatalog, String> {
        val context = loadAvailableContext().getOrElse { return Result.Failure(it) }
        val epoch = ensureConnectedLocked(context).getOrElse { return Result.Failure(it) }
        val startVersion = state.value.catalogVersion
        val fetched = action(context).getOrElse { return Result.Failure(it) }
        return finishCatalogOperation(epoch, startVersion, fetched)
    }

    private fun finishCatalogOperation(
        epoch: Long,
        startVersion: Long,
        fetched: ProviderCatalog,
    ): Result<ProviderCatalog, String> {
        val now = state.value
        if (!isConnectionActive(now, epoch)) return Result.Failure("Provider settings stopped.")
        if (now.catalogVersion == startVersion) {
            stateful.update { applyFetchedCatalog(this, epoch, startVersion, fetched) }
        }
        return Result.Success(fetched)
    }

    private fun applyFetchedCatalog(
        current: ProviderCoordinatorState,
        epoch: Long,
        startVersion: Long,
        fetched: ProviderCatalog,
    ): ProviderCoordinatorState {
        if (!canApplyFetchedCatalog(current, epoch, startVersion)) return current
        return applyCatalogUpdate(current, fetched, incrementVersion = false)
    }

    private fun canApplyFetchedCatalog(
        current: ProviderCoordinatorState,
        epoch: Long,
        startVersion: Long,
    ): Boolean = current.available && current.connectionEpoch == epoch && current.catalogVersion == startVersion

    private fun applyCatalogUpdate(
        current: ProviderCoordinatorState,
        fetched: ProviderCatalog,
        incrementVersion: Boolean,
    ): ProviderCoordinatorState {
        val nextRev = nextActivityRevision(current.activityRevision, current.refreshing, fetched.refreshing)
        val clearedQueries = if (catalogContentChanged(current.catalog, fetched)) emptyList() else current.queries
        val nextVersion = if (incrementVersion) current.catalogVersion + 1 else current.catalogVersion
        return current.copy(
            catalog = fetched,
            catalogVersion = nextVersion,
            loadError = null,
            queries = clearedQueries,
            refreshing = fetched.refreshing,
            activityRevision = nextRev,
        )
    }

    private fun nextActivityRevision(current: Long, wasRefreshing: Boolean, isRefreshing: Boolean): Long =
        if (wasRefreshing || isRefreshing) current + 1 else current

    private suspend fun ensureConnectedLocked(context: ProviderContext): Result<Long, String> {
        val current = state.value
        if (!current.available) return Result.Failure("Provider settings are closed.")
        if (current.connected && host.isConnected()) return Result.Success(current.connectionEpoch)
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
        return activateConnectedOwner(owner)
    }

    private suspend fun connectHostUnderLock(cwd: String, owner: String): Result<*, String> = withContext(NonCancellable) {
        val reservation = projectLock.reserveProjectChange().getOrElse { return@withContext Result.Failure(it) }
        try {
            host.connect(cwd, owner, DisplayPolicy.VirtualOnly)
        } finally {
            projectLock.releaseProjectChange(reservation)
        }
    }

    private fun activateConnectedOwner(owner: String): Result<Long, String> {
        if (!state.value.available) return Result.Failure("Provider settings are closed.")
        stateful.update {
            if (!available) this
            else copy(connected = true, connectionEpoch = connectionEpoch + 1, refreshing = false, activeOwner = owner)
        }
        val snapshot = state.value
        if (!isConnectedWithOwner(snapshot, owner)) return Result.Failure("Provider settings stopped.")
        return Result.Success(snapshot.connectionEpoch)
    }

    private fun isConnectedWithOwner(snapshot: ProviderCoordinatorState, owner: String): Boolean =
        snapshot.available && snapshot.connected && snapshot.activeOwner == owner

    private suspend fun cleanupFailedConnection(owner: String) {
        withContext(NonCancellable) {
            host.disconnect().handleFailure { }
            unregisterDeviceOwner(owner)
        }
    }

    private suspend fun unregisterDeviceOwner(owner: String) {
        captureResult("Unregister provider device owner.") { deviceControl.unregister(owner) }.handleFailure { }
    }

    private suspend fun disconnectLocked(message: String) {
        val owner = detachState(message)
        withContext(NonCancellable) {
            host.disconnect().handleFailure { }
            owner?.let { captureResult("Unregister provider device owner.") { deviceControl.unregister(it) }.handleFailure { } }
        }
    }

    private fun handleDisconnected(message: String) {
        val owner = detachState(message)
        owner?.let {
            scope.launch { captureResult("Unregister provider device owner.") { deviceControl.unregister(it) }.handleFailure { } }
        }
    }

    private fun detachState(message: String): String? {
        val owner = state.value.activeOwner
        stateful.update {
            val cat = catalog
            val nextCatalog = cat?.copy(
                refreshing = false,
                refreshError = if (cat.refreshing) message else cat.refreshError,
                connectedDraftId = null,
            )
            val clearedQueries = if (catalogContentChanged(cat, nextCatalog)) emptyList() else queries
            copy(
                connected = false,
                connectionEpoch = connectionEpoch + 1,
                refreshing = false,
                activeOwner = null,
                catalog = nextCatalog,
                queries = clearedQueries,
            )
        }
        return owner
    }

    private suspend fun <T> withRequestTracking(block: suspend () -> Result<T, String>): Result<T, String> {
        currentCoroutineContext().ensureActive()
        val requestId = UUID.randomUUID().toString()
        stateful.update {
            if (!available) this
            else copy(inFlightRequests = inFlightRequests + requestId, working = true, activityRevision = activityRevision + 1)
        }
        if (requestId !in state.value.inFlightRequests) return Result.Failure("Provider settings are closed.")
        return try {
            block()
        } finally {
            stateful.update {
                val next = inFlightRequests - requestId
                copy(inFlightRequests = next, working = available && next.isNotEmpty())
            }
        }
    }
}
