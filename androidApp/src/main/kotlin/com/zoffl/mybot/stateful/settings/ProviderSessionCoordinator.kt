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
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineDispatcher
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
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
    ioDispatcher: CoroutineDispatcher,
    private val host: ProviderHostGateway,
    private val sessions: ProjectChats,
    private val projectLock: ProjectLock,
    private val visibility: AppVisibility,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val operations = Mutex()
    private val mutableState = MutableStateFlow(ProviderCoordinatorState())
    val state: StateFlow<ProviderCoordinatorState> = mutableState.asStateFlow()
    private val mutableAuthEvents = MutableSharedFlow<ProviderAuthUpdate>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val authEvents: Flow<ProviderAuthUpdate> = mutableAuthEvents.asSharedFlow()

    @Volatile private var activeOwner: String? = null
    private var inFlightRequests = 0

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            host.events.collect { event ->
                when (event) {
                    is ProviderHostEvent.Catalog -> mutableState.update { current ->
                        val nextRevision = if (current.refreshing || event.value.refreshing) current.activityRevision + 1 else current.activityRevision
                        current.copy(
                            catalog = event.value,
                            catalogVersion = current.catalogVersion + 1,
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
            combine(mutableState, visibility.state) { coord, vis ->
                if (coord.available && coord.connected && !vis.visible && !coord.working && !coord.refreshing) {
                    IdleDisconnectKey(coord.connectionEpoch, coord.activityRevision, vis.revision)
                } else null
            }.distinctUntilChanged().collectLatest { key ->
                if (key == null) return@collectLatest
                delay(15.minutes)
                currentCoroutineContext().ensureActive()
                operations.withLock {
                    val coord = mutableState.value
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
            if (!mutableState.value.available) return@withLock Result.Failure("Provider settings are closed.")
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
            if (!mutableState.value.available) return@withLock Result.Failure("Provider settings are closed.")
            val epoch = ensureConnectedLocked(context).getOrElse { return@withLock Result.Failure(it) }
            val startVersion = mutableState.value.catalogVersion
            val catalog = host.queryCatalog(context, query).getOrElse { return@withLock Result.Failure(it) }
            val now = mutableState.value
            if (!now.available || !now.connected || now.connectionEpoch != epoch) {
                return@withLock Result.Failure("Provider settings stopped.")
            }
            Result.Success(ProviderQueryResult(context, catalog, startVersion, stale = now.catalogVersion != startVersion))
        }
    }

    fun answerAuthentication(answer: String): Result<Unit, String> = host.answerAuthentication(answer)

    fun beginClose() {
        mutableState.update { it.copy(available = false, refreshing = false, working = false) }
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
                if (!mutableState.value.available) return@withLock Result.Failure("Provider settings are closed.")
                val context = sessions.providerContext().getOrElse { return@withLock Result.Failure(it) }
                currentCoroutineContext().ensureActive()
                val epoch = ensureConnectedLocked(context).getOrElse { return@withLock Result.Failure(it) }
                val startVersion = mutableState.value.catalogVersion
                val catalog = action(context).getOrElse { return@withLock Result.Failure(it) }
                val now = mutableState.value
                if (!now.available || !now.connected || now.connectionEpoch != epoch) {
                    return@withLock Result.Failure("Provider settings stopped.")
                }
                if (now.catalogVersion == startVersion) {
                    mutableState.update { current ->
                        if (current.connectionEpoch != epoch) current
                        else {
                            val nextRev = if (current.refreshing || catalog.refreshing) current.activityRevision + 1 else current.activityRevision
                            current.copy(catalog = catalog, refreshing = catalog.refreshing, activityRevision = nextRev)
                        }
                    }
                }
                Result.Success(catalog)
            }
        }

    private suspend fun ensureConnectedLocked(context: ProviderContext): Result<Long, String> {
        val current = mutableState.value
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
            if (!mutableState.value.available) return Result.Failure("Provider settings are closed.")
            activeOwner = owner
            val nextEpoch = mutableState.value.connectionEpoch + 1
            mutableState.update { it.copy(connected = true, connectionEpoch = nextEpoch, refreshing = false) }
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
        mutableState.update { current ->
            val cat = current.catalog
            current.copy(
                connected = false,
                connectionEpoch = current.connectionEpoch + 1,
                refreshing = false,
                catalog = cat?.copy(refreshing = false, refreshError = if (cat.refreshing) message else cat.refreshError, connectedDraftId = null),
            )
        }
        return owner
    }

    private suspend fun <T> withRequestTracking(block: suspend () -> Result<T, String>): Result<T, String> {
        currentCoroutineContext().ensureActive()
        if (!mutableState.value.available) return Result.Failure("Provider settings are closed.")
        val admitted = synchronized(this) {
            if (!mutableState.value.available) false
            else {
                inFlightRequests++
                mutableState.update { it.copy(working = it.available, activityRevision = it.activityRevision + 1) }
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
                mutableState.update { it.copy(working = it.available && stillWorking) }
            }
        }
    }
}
