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
                        if (!available) return@update this
                        val nextRevision = if (refreshing || event.value.refreshing) activityRevision + 1 else activityRevision
                        val clearedQueries = if (catalogContentChanged(catalog, event.value)) emptyList() else queries
                        copy(
                            catalog = event.value,
                            catalogVersion = catalogVersion + 1,
                            loadError = null,
                            queries = clearedQueries,
                            refreshing = event.value.refreshing,
                            activityRevision = nextRevision,
                        )
                    }
                    is ProviderHostEvent.Auth -> mutableAuthEvents.tryEmit(event.update)
                    is ProviderHostEvent.Disconnected -> handleDisconnected(event.message)
                }
            }
        }
        scope.launch {
            state.map { coord ->
                if (coord.available && coord.connected && !coord.appVisible && !coord.working && !coord.refreshing) {
                    IdleDisconnectKey(coord.connectionEpoch, coord.activityRevision, coord.visibilityRevision)
                } else null
            }.distinctUntilChanged().collectLatest { key ->
                if (key == null) return@collectLatest
                delay(15.minutes)
                currentCoroutineContext().ensureActive()
                operations.withLock {
                    val coord = state.value
                    val stillIdle = coord.available && coord.connected && !coord.appVisible && !coord.working && !coord.refreshing &&
                        coord.connectionEpoch == key.epoch && coord.activityRevision == key.activityRevision && coord.visibilityRevision == key.visibilityRevision
                    if (stillIdle) disconnectLocked("Provider settings stopped.")
                }
            }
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
        operations.withLock {
            if (!state.value.available) return@withLock Result.Failure("Provider settings are closed.")
            val context = sessions.providerContext().getOrElse { return@withLock Result.Failure(it) }
            currentCoroutineContext().ensureActive()
            if (!state.value.available) return@withLock Result.Failure("Provider settings are closed.")
            reuseCachedQuery(context, query)?.let { return@withLock Result.Success(it) }
            val epoch = ensureConnectedLocked(context).getOrElse { return@withLock Result.Failure(it) }
            val startVersion = state.value.catalogVersion
            val fetched = host.queryCatalog(context, query).getOrElse { return@withLock Result.Failure(it) }
            val now = state.value
            if (!now.available || !now.connected || now.connectionEpoch != epoch) {
                return@withLock Result.Failure("Provider settings stopped.")
            }
            if (now.catalogVersion == startVersion) {
                cacheQuery(context, query, fetched, startVersion)
            }
            Result.Success(fetched)
        }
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
        val cached = snapshot.queries.firstOrNull { it.context == context && it.query == query } ?: return null
        stateful.update {
            if (cached in queries) copy(queries = queries.filterNot { it == cached } + cached) else this
        }
        val latest = snapshot.catalog
        return cached.catalog.copy(
            refreshing = latest?.refreshing == true,
            refreshError = latest?.refreshError,
        )
    }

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
            operations.withLock {
                if (!state.value.available) return@withLock Result.Failure("Provider settings are closed.")
                val context = sessions.providerContext().getOrElse { return@withLock Result.Failure(it) }
                currentCoroutineContext().ensureActive()
                val epoch = ensureConnectedLocked(context).getOrElse { return@withLock Result.Failure(it) }
                val startVersion = state.value.catalogVersion
                val fetched = action(context).getOrElse { return@withLock Result.Failure(it) }
                val now = state.value
                if (!now.available || !now.connected || now.connectionEpoch != epoch) {
                    return@withLock Result.Failure("Provider settings stopped.")
                }
                if (now.catalogVersion == startVersion) {
                    stateful.update {
                        if (!available || connectionEpoch != epoch || catalogVersion != startVersion) this
                        else {
                            val nextRev = if (refreshing || fetched.refreshing) activityRevision + 1 else activityRevision
                            val clearedQueries = if (catalogContentChanged(catalog, fetched)) emptyList() else queries
                            copy(
                                catalog = fetched,
                                loadError = null,
                                queries = clearedQueries,
                                refreshing = fetched.refreshing,
                                activityRevision = nextRev,
                            )
                        }
                    }
                }
                Result.Success(fetched)
            }
        }

    private suspend fun ensureConnectedLocked(context: ProviderContext): Result<Long, String> {
        val current = state.value
        if (!current.available) return Result.Failure("Provider settings are closed.")
        if (current.connected && host.isConnected()) return Result.Success(current.connectionEpoch)
        val owner = deviceControl.register(DisplayPolicy.VirtualOnly, context.cwd)
        var connected = false
        try {
            val connectResult = withContext(NonCancellable) {
                val reservation = projectLock.reserveProjectChange().getOrElse { return@withContext Result.Failure(it) }
                try {
                    host.connect(context.cwd, owner, DisplayPolicy.VirtualOnly)
                } finally {
                    projectLock.releaseProjectChange(reservation)
                }
            }
            connectResult.handleFailure {
                currentCoroutineContext().ensureActive()
                return Result.Failure(it)
            }
            currentCoroutineContext().ensureActive()
            if (!state.value.available) return Result.Failure("Provider settings are closed.")
            stateful.update {
                if (!available) this
                else copy(connected = true, connectionEpoch = connectionEpoch + 1, refreshing = false, activeOwner = owner)
            }
            val snapshot = state.value
            if (!snapshot.available || !snapshot.connected || snapshot.activeOwner != owner) {
                return Result.Failure("Provider settings stopped.")
            }
            connected = true
            return Result.Success(snapshot.connectionEpoch)
        } finally {
            if (!connected) withContext(NonCancellable) {
                host.disconnect().handleFailure { }
                captureResult("Unregister provider device owner.") { deviceControl.unregister(owner) }.handleFailure { }
            }
        }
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
