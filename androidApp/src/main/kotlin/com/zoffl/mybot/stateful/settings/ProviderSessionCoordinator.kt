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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class ProviderCoordinatorState(
    val available: Boolean = true,
    val connected: Boolean = false,
    val working: Boolean = false,
    val catalog: ProviderCatalog? = null,
    val catalogVersion: Long = 0L,
    val connectionEpoch: Long = 0L,
    val refreshing: Boolean = false,
    val activityRevision: Long = 0L,
)

data class ProviderQueryResult(val context: ProviderContext, val catalog: ProviderCatalog, val catalogVersion: Long, val stale: Boolean)

private data class IdleDisconnectKey(val epoch: Long, val activityRevision: Long, val visibilityRevision: Long)

class ProviderSessionCoordinator(
    private val deviceControl: AndroidDeviceControl,
    dispatchers: AppDispatchers,
    private val host: ProviderHostGateway,
    private val sessions: ProjectChats,
    private val projectLock: ProjectLock,
    private val visibility: AppVisibility,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val operations = Mutex()
    private val stateful: Stateful<ProviderCoordinatorState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = ProviderCoordinatorState(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<ProviderCoordinatorState> = stateful.state
    private val mutableAuthEvents = MutableSharedFlow<ProviderAuthUpdate>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val authEvents: Flow<ProviderAuthUpdate> = mutableAuthEvents.asSharedFlow()

    @Volatile private var activeOwner: String? = null
    private var inFlightRequests = 0

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            host.events.collect { event ->
                when (event) {
                    is ProviderHostEvent.Catalog -> stateful.update {
                        val nextRevision = if (refreshing || event.value.refreshing) activityRevision + 1 else activityRevision
                        copy(
                            catalog = event.value,
                            catalogVersion = catalogVersion + 1,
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
            combine(state, visibility.state) { coord, vis ->
                if (coord.available && coord.connected && !vis.visible && !coord.working && !coord.refreshing) {
                    IdleDisconnectKey(coord.connectionEpoch, coord.activityRevision, vis.revision)
                } else null
            }.distinctUntilChanged().collectLatest { key ->
                if (key == null) return@collectLatest
                delay(15.minutes)
                currentCoroutineContext().ensureActive()
                operations.withLock {
                    val coord = state.value
                    val vis = visibility.state.value
                    val stillIdle = coord.available && coord.connected && !vis.visible && !coord.working && !coord.refreshing &&
                        coord.connectionEpoch == key.epoch && coord.activityRevision == key.activityRevision && vis.revision == key.visibilityRevision
                    if (stillIdle) disconnectLocked("Provider settings stopped.")
                }
            }
        }
    }

    suspend fun resolveContext(): Result<ProviderContext, String> = withRequestTracking {
        operations.withLock {
            if (!state.value.available) return@withLock Result.Failure("Provider settings are closed.")
            sessions.providerContext()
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

    suspend fun queryCatalog(context: ProviderContext, query: ProviderQuery): Result<ProviderQueryResult, String> = withRequestTracking {
        operations.withLock {
            if (!state.value.available) return@withLock Result.Failure("Provider settings are closed.")
            val epoch = ensureConnectedLocked(context).getOrElse { return@withLock Result.Failure(it) }
            val startVersion = state.value.catalogVersion
            val catalog = host.queryCatalog(context, query).getOrElse { return@withLock Result.Failure(it) }
            val now = state.value
            if (!now.available || !now.connected || now.connectionEpoch != epoch) {
                return@withLock Result.Failure("Provider settings stopped.")
            }
            Result.Success(ProviderQueryResult(context, catalog, startVersion, stale = now.catalogVersion != startVersion))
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
                        if (connectionEpoch != epoch) this
                        else {
                            val nextRev = if (refreshing || fetched.refreshing) activityRevision + 1 else activityRevision
                            copy(catalog = fetched, refreshing = fetched.refreshing, activityRevision = nextRev)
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
            val reservation = projectLock.reserveProjectChange().getOrElse { return Result.Failure(it) }
            try {
                host.connect(context.cwd, owner, DisplayPolicy.VirtualOnly).handleFailure { return Result.Failure(it) }
            } finally {
                projectLock.releaseProjectChange(reservation)
            }
            currentCoroutineContext().ensureActive()
            if (!state.value.available) return Result.Failure("Provider settings are closed.")
            activeOwner = owner
            val nextEpoch = state.value.connectionEpoch + 1
            stateful.update { copy(connected = true, connectionEpoch = nextEpoch, refreshing = false) }
            connected = true
            return Result.Success(nextEpoch)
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
        val owner = activeOwner
        activeOwner = null
        stateful.update {
            val cat = catalog
            copy(
                connected = false,
                connectionEpoch = connectionEpoch + 1,
                refreshing = false,
                catalog = cat?.copy(refreshing = false, refreshError = if (cat.refreshing) message else cat.refreshError, connectedDraftId = null),
            )
        }
        return owner
    }

    private suspend fun <T> withRequestTracking(block: suspend () -> Result<T, String>): Result<T, String> {
        currentCoroutineContext().ensureActive()
        if (!state.value.available) return Result.Failure("Provider settings are closed.")
        val admitted = synchronized(this) {
            if (!state.value.available) false
            else {
                inFlightRequests++
                stateful.update { copy(working = available, activityRevision = activityRevision + 1) }
                true
            }
        }
        if (!admitted) return Result.Failure("Provider settings are closed.")
        return try {
            block()
        } finally {
            synchronized(this) {
                inFlightRequests--
                val stillWorking = inFlightRequests > 0
                stateful.update { copy(working = available && stillWorking) }
            }
        }
    }
}
