package com.zoffl.android.bot.stateful.settings

import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderContext
import com.zoffl.android.bot.gateway.settings.ProviderHostEvent
import com.zoffl.android.bot.gateway.settings.ProviderHostGateway
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.gateway.settings.ProviderRequestFailure
import com.zoffl.android.bot.gateway.settings.providerRequestFailureMessage
import com.zoffl.android.bot.stateful.AppVisibility
import com.zoffl.android.bot.stateful.AppVisibilityState
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private data class IdleDisconnectCandidate(
    val activityRevision: Long,
    val visibilityRevision: Long,
)

private fun isRefreshingCatalog(active: ProviderCoordinatorState.Active): Boolean {
    val catalog = active.content.catalogOrNull() ?: return false
    return catalog.refreshing
}

private fun isActiveBusy(active: ProviderCoordinatorState.Active, visibility: AppVisibilityState): Boolean =
    active.working or visibility.visible or isRefreshingCatalog(active)

private fun isIdleEligible(active: ProviderCoordinatorState.Active, visibility: AppVisibilityState): Boolean =
    (!isActiveBusy(active, visibility)) and active.connected

private fun idleCandidateOf(
    coordinator: ProviderCoordinatorState,
    visibility: AppVisibilityState,
): IdleDisconnectCandidate? {
    if (coordinator !is ProviderCoordinatorState.Active) return null
    if (!isIdleEligible(coordinator, visibility)) return null
    return IdleDisconnectCandidate(coordinator.activityRevision, visibility.revision)
}

class ProviderSessionCoordinator(
    private val deviceControl: AndroidDeviceControl,
    dispatchers: AppDispatchers,
    private val host: ProviderHostGateway,
    private val sessions: ProjectChats,
    private val projectLock: ProjectLock,
    private val visibility: AppVisibility,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val connectionLock = Mutex()
    private val requestLock = Any()
    private var activeRequestCount = 0
    private val connectionEpoch = AtomicLong(0L)
    private val mutableState = MutableStateFlow<ProviderCoordinatorState>(ProviderCoordinatorState.Active())
    val state: StateFlow<ProviderCoordinatorState> = mutableState.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            host.events.collect(::handleHostEvent)
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            combine(state, visibility.state, ::idleCandidateOf)
                .distinctUntilChanged()
                .collectLatest(::awaitAndDisconnectIfIdle)
        }
    }

    private fun handleHostEvent(event: ProviderHostEvent) {
        when (event) {
            is ProviderHostEvent.Catalog -> mutableState.update { applyActiveCatalog(it, event.value) }
            is ProviderHostEvent.Disconnected -> handleDisconnected(event.message, event.owner)
            is ProviderHostEvent.Auth -> Unit
        }
    }

    private fun handleDisconnected(message: String, owner: String?) {
        detachCoordinatorState(message)
        if (owner != null) {
            scope.launch { unregisterOwner(owner) }
        }
    }

    private suspend fun awaitAndDisconnectIfIdle(candidate: IdleDisconnectCandidate?) {
        if (candidate == null) return
        delay(15.minutes)
        if (visibility.state.value.visible) return
        captureResult("Disconnect idle provider host.") {
            disconnectIfIdle(candidate.activityRevision)
        }.handleFailure { }
    }

    suspend fun load(): Result<Unit, String> {
        when (val current = mutableState.value) {
            ProviderCoordinatorState.Closed -> return Result.Failure("Provider settings are closed.")
            is ProviderCoordinatorState.Active -> if (current.content is ProviderCoordinatorCatalog.Loaded) {
                return Result.Success(Unit)
            }
        }
        val result = runCatalogOperation { ctx -> host.getCatalogCoalesced(ctx) }.map { }
        if (result is Result.Failure) {
            mutableState.update { applyInitialLoadFailure(it, result.error) }
        }
        return result
    }

    suspend fun refreshCatalog(): Result<ProviderCatalog, String> = withRequestTracking {
        runRefreshCatalog()
    }

    suspend fun setDefault(model: ModelRef): Result<ProviderCatalog, String> =
        runCatalogOperation { ctx -> host.setDefault(ctx, model) }

    suspend fun setEffort(model: ModelRef, level: String): Result<ProviderCatalog, String> =
        runCatalogOperation { ctx -> host.setEffort(ctx, model, level) }

    suspend fun login(
        provider: String,
        method: String,
        draftId: String?,
        sessionToken: String = UUID.randomUUID().toString(),
    ): Result<ProviderCatalog, String> =
        runCatalogOperation { ctx -> host.login(ctx, provider, method, draftId, sessionToken) }

    suspend fun saveProvider(draftId: String): Result<ProviderCatalog, String> =
        runCatalogOperation { ctx -> host.saveProvider(ctx, draftId) }

    suspend fun discardProvider(draftId: String): Result<ProviderCatalog, String> =
        runCatalogOperation { ctx -> host.discardProvider(ctx, draftId) }

    suspend fun discardProviderIfConnected(draftId: String): Result<Unit, String> = withRequestTracking {
        if (!isConnected()) return@withRequestTracking Result.Success(Unit)
        val context = loadAvailableContext().getOrElse { return@withRequestTracking Result.Failure(it) }
        host.discardProviderIfConnected(context, draftId)
    }

    suspend fun removeProvider(provider: String): Result<ProviderCatalog, String> =
        runCatalogOperation { ctx -> host.logoutProvider(ctx, provider) }

    suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> = withRequestTracking {
        val context = loadAvailableContext().getOrElse { return@withRequestTracking Result.Failure(it) }
        val wasConnected = isConnected()
        when (val initial = host.queryCatalog(context, query)) {
            is Result.Success -> Result.Success(withLiveRefreshFlags(mutableState.value, initial.value))
            is Result.Failure -> handleInitialQueryFailure(context, query, wasConnected, initial.error)
        }
    }

    private suspend fun disconnectIfIdle(expectedRevision: Long) {
        connectionLock.withLock {
            if (!detachIfIdle(expectedRevision)) return@withLock
            teardownHostConnection("Disconnect provider host.") { host.disconnect() }
        }
    }

    suspend fun close() {
        synchronized(requestLock) {
            connectionEpoch.incrementAndGet()
            mutableState.update { ProviderCoordinatorState.Closed }
        }
        scope.cancel()
        teardownHostConnection("Close provider host.") { host.close() }
    }

    private fun detachIfIdle(expectedRevision: Long): Boolean = synchronized(requestLock) {
        var detached = false
        mutableState.update { current ->
            if (!isIdleAtRevision(current, expectedRevision) || activeRequestCount > 0) return@update current
            detached = true
            connectionEpoch.incrementAndGet()
            detachActiveCoordinator(current, "Provider settings stopped.")
        }
        detached
    }

    private fun isConnected(): Boolean =
        (mutableState.value as? ProviderCoordinatorState.Active)?.connected == true

    private suspend fun handleInitialQueryFailure(
        context: ProviderContext,
        query: ProviderQuery,
        wasConnected: Boolean,
        failure: ProviderRequestFailure,
    ): Result<ProviderCatalog, String> {
        if (wasConnected || failure !is ProviderRequestFailure.Disconnected) {
            return Result.Failure(providerRequestFailureMessage(failure))
        }
        return connectAndQueryCatalog(context, query)
    }

    private suspend fun connectAndQueryCatalog(
        context: ProviderContext,
        query: ProviderQuery,
    ): Result<ProviderCatalog, String> {
        ensureConnected(context).handleFailure { return Result.Failure(it) }
        val fetched = host.queryCatalog(context, query).getOrElse { return Result.Failure(providerRequestFailureMessage(it)) }
        val snapshot = mutableState.value
        if (snapshot !is ProviderCoordinatorState.Active || !snapshot.connected) {
            return Result.Failure("Provider settings stopped.")
        }
        return Result.Success(withLiveRefreshFlags(snapshot, fetched))
    }

    private suspend fun runRefreshCatalog(): Result<ProviderCatalog, String> {
        mutableState.update(::clearActiveRefreshError)
        val context = loadAvailableContext().getOrElse { error ->
            mutableState.update { applyActiveRefreshFailure(it, error) }
            return Result.Failure(error)
        }
        ensureConnected(context).handleFailure { error ->
            mutableState.update { if (shouldApplyConnectRefreshFailure(it)) applyActiveRefreshFailure(it, error) else it }
            return Result.Failure(error)
        }
        val fetched = host.refreshCatalog(context).getOrElse { error ->
            val message = providerRequestFailureMessage(error)
            mutableState.update {
                if (shouldApplyFetchRefreshFailure(it, error)) applyActiveRefreshFailure(it, message) else it
            }
            return Result.Failure(message)
        }
        return commitCatalog(fetched)
    }

    private suspend fun runCatalogOperation(
        action: suspend (ProviderContext) -> Result<ProviderCatalog, String>,
    ): Result<ProviderCatalog, String> = withRequestTracking {
        val context = loadAvailableContext().getOrElse { return@withRequestTracking Result.Failure(it) }
        ensureConnected(context).handleFailure { return@withRequestTracking Result.Failure(it) }
        val fetched = action(context).getOrElse { return@withRequestTracking Result.Failure(it) }
        commitCatalog(fetched)
    }

    private fun commitCatalog(fetched: ProviderCatalog): Result<ProviderCatalog, String> {
        val updated = mutableState.updateAndGet { applyCatalogIfConnected(it, fetched) }
        if (updated !is ProviderCoordinatorState.Active) return Result.Failure("Provider settings are closed.")
        if (!updated.connected) return Result.Failure("Provider settings stopped.")
        return Result.Success(fetched)
    }

    private suspend fun loadAvailableContext(): Result<ProviderContext, String> {
        if (mutableState.value is ProviderCoordinatorState.Closed) {
            return Result.Failure("Provider settings are closed.")
        }
        val context = sessions.providerContext().getOrElse { return Result.Failure(it) }
        currentCoroutineContext().ensureActive()
        if (mutableState.value is ProviderCoordinatorState.Closed) {
            return Result.Failure("Provider settings are closed.")
        }
        return Result.Success(context)
    }

    private suspend fun ensureConnected(context: ProviderContext): Result<Unit, String> {
        checkConnectedSnapshot()?.let { return it }
        return connectionLock.withLock {
            checkConnectedSnapshot()?.let { return@withLock it }
            openHostConnection(context.cwd)
        }
    }

    private fun checkConnectedSnapshot(): Result<Unit, String>? = when (val current = mutableState.value) {
        ProviderCoordinatorState.Closed -> Result.Failure("Provider settings are closed.")
        is ProviderCoordinatorState.Active -> if (current.connected) Result.Success(Unit) else null
    }

    private suspend fun openHostConnection(cwd: String): Result<Unit, String> {
        val startEpoch = connectionEpoch.get()
        val owner = deviceControl.register(DisplayPolicy.VirtualOnly)
        var adopted = false
        return try {
            val opened = connectHostWithProjectLock(cwd, owner).getOrElse { return Result.Failure(it) }
            adopted = opened
            confirmConnectedOrDisconnect(startEpoch)
        } finally {
            if (!adopted) withContext(NonCancellable) { unregisterOwner(owner) }
        }
    }

    private fun markConnectedIfSameEpoch(startEpoch: Long): ProviderCoordinatorState = synchronized(requestLock) {
        if (connectionEpoch.get() != startEpoch) mutableState.value
        else mutableState.updateAndGet(::markActiveConnected)
    }

    private fun markActiveConnected(current: ProviderCoordinatorState): ProviderCoordinatorState =
        if (current is ProviderCoordinatorState.Active) current.copy(connected = true) else current

    private fun isConnectedState(state: ProviderCoordinatorState): Boolean =
        state is ProviderCoordinatorState.Active && state.connected

    private fun disconnectedMessage(state: ProviderCoordinatorState): String =
        if (state is ProviderCoordinatorState.Closed) "Provider settings are closed." else "Provider settings stopped."

    private suspend fun confirmConnectedOrDisconnect(startEpoch: Long): Result<Unit, String> {
        val updated = markConnectedIfSameEpoch(startEpoch)
        if (isConnectedState(updated)) return Result.Success(Unit)
        return disconnectUnconfirmedConnection(disconnectedMessage(updated))
    }

    private suspend fun disconnectUnconfirmedConnection(message: String): Result<Unit, String> {
        detachCoordinatorState(message)
        teardownHostConnection("Disconnect provider host.") { host.disconnect() }
        return Result.Failure(message)
    }

    private suspend fun connectHostWithProjectLock(cwd: String, owner: String): Result<Boolean, String> {
        val reservation = projectLock.reserveProjectChange().getOrElse { return Result.Failure(it) }
        return try {
            host.connect(cwd, owner, DisplayPolicy.VirtualOnly)
        } finally {
            withContext(NonCancellable) { projectLock.releaseProjectChange(reservation) }
        }
    }

    private fun detachCoordinatorState(message: String) {
        synchronized(requestLock) {
            connectionEpoch.incrementAndGet()
            mutableState.update { detachActiveCoordinator(it, message) }
        }
    }

    private suspend fun teardownHostConnection(
        errorMessage: String,
        action: suspend () -> Result<String?, String>,
    ) {
        var owner: String? = null
        try {
            owner = captureResult(errorMessage) { action() }.flatMap { it }.getOrElse { null }
        } finally {
            val releaseOwner = owner
            if (releaseOwner != null) {
                withContext(NonCancellable) { unregisterOwner(releaseOwner) }
            }
        }
    }

    private suspend fun unregisterOwner(owner: String) {
        captureResult("Unregister provider device owner.") { deviceControl.unregister(owner) }.handleFailure { }
    }

    private suspend fun <T> withRequestTracking(
        block: suspend () -> Result<T, String>,
    ): Result<T, String> {
        currentCoroutineContext().ensureActive()
        if (!acquireRequestSlot()) return Result.Failure("Provider settings are closed.")
        return try {
            block()
        } finally {
            releaseRequestSlot()
        }
    }

    private fun acquireRequestSlot(): Boolean = synchronized(requestLock) {
        val updated = mutableState.updateAndGet { current ->
            val active = current as? ProviderCoordinatorState.Active ?: return@updateAndGet current
            active.copy(working = true, activityRevision = active.activityRevision + 1L)
        }
        if (updated !is ProviderCoordinatorState.Active) return false
        activeRequestCount++
        true
    }

    private fun releaseRequestSlot() {
        synchronized(requestLock) {
            activeRequestCount = (activeRequestCount - 1).coerceAtLeast(0)
            val stillWorking = activeRequestCount > 0
            mutableState.update { current ->
                val active = current as? ProviderCoordinatorState.Active ?: return@update current
                active.copy(working = stillWorking)
            }
        }
    }
}
