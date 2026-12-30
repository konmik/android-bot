package com.zoffl.android.bot.stateful.device

import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.util.Result
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull

sealed interface DeviceOwnerState {
    data object Available : DeviceOwnerState
    data class NeedsAccess(val generation: Long) : DeviceOwnerState
    data object Stopped : DeviceOwnerState
}

data class RegisteredDeviceOwner(
    val context: DeviceOwnerContext,
    val status: DeviceOwnerState = DeviceOwnerState.Available,
)

sealed interface DeviceLeaseState {
    data class Held(
        val leaseId: String,
        val owner: String,
        val generation: Long,
    ) : DeviceLeaseState

    data class Invalidated(
        val leaseId: String,
        val owner: String,
        val generation: Long,
    ) : DeviceLeaseState

    data class Releasing(
        val leaseId: String,
        val owner: String,
        val generation: Long,
    ) : DeviceLeaseState
}

val DeviceLeaseState.leaseId: String
    get() = when (this) {
        is DeviceLeaseState.Held -> leaseId
        is DeviceLeaseState.Invalidated -> leaseId
        is DeviceLeaseState.Releasing -> leaseId
    }

val DeviceLeaseState.owner: String
    get() = when (this) {
        is DeviceLeaseState.Held -> owner
        is DeviceLeaseState.Invalidated -> owner
        is DeviceLeaseState.Releasing -> owner
    }

val DeviceLeaseState.generation: Long
    get() = when (this) {
        is DeviceLeaseState.Held -> generation
        is DeviceLeaseState.Invalidated -> generation
        is DeviceLeaseState.Releasing -> generation
    }

data class DeviceControlLeasesState(
    val owners: Map<String, RegisteredDeviceOwner> = emptyMap(),
    val lease: DeviceLeaseState? = null,
)

data class ReleaseTransition(
    val started: DeviceLeaseState.Releasing?,
    val existing: DeviceLeaseState.Releasing?,
)

private data class InternalLeaseTracking(
    val executingLeaseId: String? = null,
    val pendingInvalidations: List<DeviceLeaseState.Invalidated> = emptyList(),
)

private data class InternalLeasesState(
    val published: DeviceControlLeasesState = DeviceControlLeasesState(),
    val tracking: InternalLeaseTracking = InternalLeaseTracking(),
)

private fun activeLeaseOwnerOf(state: DeviceControlLeasesState): String? = when (val lease = state.lease) {
    is DeviceLeaseState.Held -> lease.owner
    is DeviceLeaseState.Invalidated -> lease.owner
    else -> null
}

fun isLeaseHeld(state: DeviceControlLeasesState, leaseId: String): Boolean {
    val lease = state.lease as? DeviceLeaseState.Held ?: return false
    return lease.leaseId == leaseId
}

private fun invalidLeaseOwner(): Result<Nothing, DeviceError> =
    Result.Failure(DeviceError("invalid_owner", "The conversation is no longer active."))

class DeviceControlLeases {
    private val stateLock = Any()
    private val internalState = MutableStateFlow(InternalLeasesState())
    private val mutableState = MutableStateFlow(DeviceControlLeasesState())
    val state: StateFlow<DeviceControlLeasesState> = mutableState.asStateFlow()

    fun register(owner: String, policy: DisplayPolicy, cwd: String?) {
        val registered = RegisteredDeviceOwner(DeviceOwnerContext(policy, cwd))
        getAndUpdateInternal { current ->
            val nextPublished = current.published.copy(owners = current.published.owners + (owner to registered))
            current.copy(published = nextPublished)
        }
    }

    fun resume(owner: String, policy: DisplayPolicy?) {
        getAndUpdateInternal { current ->
            val registered = current.published.owners[owner] ?: return@getAndUpdateInternal current
            val updatedContext = if (policy != null) registered.context.copy(policy = policy) else registered.context
            val updatedOwner = registered.copy(context = updatedContext, status = DeviceOwnerState.Available)
            current.copy(published = current.published.copy(owners = current.published.owners + (owner to updatedOwner)))
        }
    }

    fun ownerContext(owner: String): Result<DeviceOwnerContext, DeviceError> =
        synchronized(stateLock) { internalState.value.published.owners[owner] }
            ?.let { Result.Success(it.context) } ?: invalidLeaseOwner()

    fun ownerStatus(owner: String, connected: Boolean): Result<DeviceOwnerStatus, DeviceError> {
        val state = synchronized(stateLock) { internalState.value.published }
        val registered = state.owners[owner] ?: return invalidLeaseOwner()
        val activeOwner = activeLeaseOwnerOf(state)
        return Result.Success(
            DeviceOwnerStatus(
                connected = connected,
                active = activeOwner != null,
                owned = activeOwner == owner,
                stopped = registered.status == DeviceOwnerState.Stopped,
            ),
        )
    }

    fun isHeld(leaseId: String): Boolean =
        isLeaseHeld(synchronized(stateLock) { internalState.value.published }, leaseId)

    fun isPendingInvalidation(leaseId: String): Boolean = synchronized(stateLock) {
        internalState.value.tracking.pendingInvalidations.any { it.leaseId == leaseId }
    }

    fun beginExecution(
        owner: String,
        transport: AdbConnectionState,
        requiresSetup: Boolean,
    ): Result<Pair<DeviceLeaseState.Held, DisplayPolicy>, DeviceError> {
        val newLeaseId = UUID.randomUUID().toString()
        val before = getAndUpdateInternal { current ->
            applyBeginExecution(current, owner, transport, requiresSetup, newLeaseId)
        }
        return resolveBeginExecution(before, owner, transport, requiresSetup, newLeaseId)
    }

    fun endExecution(leaseId: String) {
        getAndUpdateInternal { current ->
            if (current.tracking.executingLeaseId == leaseId) {
                current.copy(tracking = current.tracking.copy(executingLeaseId = null))
            } else {
                current
            }
        }
    }

    fun invalidate(held: DeviceLeaseState.Held): DeviceLeaseState.Invalidated? {
        val before = getAndUpdateInternal { current ->
            val invalidated = invalidateLease(current.published.lease, held.leaseId) ?: return@getAndUpdateInternal current
            val nextPending = current.tracking.pendingInvalidations + invalidated
            current.copy(
                published = current.published.copy(lease = invalidated),
                tracking = current.tracking.copy(pendingInvalidations = nextPending),
            )
        }
        return invalidateLease(before.published.lease, held.leaseId)
    }

    fun finishInvalidation(leaseId: String) {
        getAndUpdateInternal { current ->
            val remaining = current.tracking.pendingInvalidations.filterNot { it.leaseId == leaseId }
            if (remaining.size == current.tracking.pendingInvalidations.size) current
            else current.copy(tracking = current.tracking.copy(pendingInvalidations = remaining))
        }
    }

    fun beginFinish(owner: String): ReleaseTransition =
        beginOwnerRelease(owner) { owners -> clearAccessRequired(owners, owner) }

    fun beginUnregister(owner: String): ReleaseTransition =
        beginOwnerRelease(owner) { owners -> owners - owner }

    fun beginStopActive(): Pair<String, ReleaseTransition>? {
        val before = getAndUpdateInternal { current ->
            val owner = activeLeaseOwnerOf(current.published) ?: return@getAndUpdateInternal current
            applyOwnerRelease(current, owner, markStopped(current.published.owners, owner))
        }
        val owner = activeLeaseOwnerOf(before.published) ?: return null
        return owner to resolveReleaseTransition(before.published.lease, owner)
    }

    fun finishRelease(target: DeviceLeaseState.Releasing) {
        getAndUpdateInternal { current ->
            val lease = current.published.lease as? DeviceLeaseState.Releasing ?: return@getAndUpdateInternal current
            if (lease.leaseId != target.leaseId) return@getAndUpdateInternal current
            val remaining = current.tracking.pendingInvalidations.filterNot { it.leaseId == target.leaseId }
            current.copy(
                published = current.published.copy(lease = null),
                tracking = current.tracking.copy(pendingInvalidations = remaining),
            )
        }
    }

    suspend fun awaitExecutionEnd(leaseId: String) {
        internalState.first { it.tracking.executingLeaseId != leaseId }
    }

    suspend fun awaitReleaseComplete(leaseId: String) {
        internalState.first { it.published.lease?.leaseId != leaseId }
    }

    suspend fun awaitPendingInvalidation(): DeviceLeaseState.Invalidated =
        internalState.mapNotNull { it.tracking.pendingInvalidations.firstOrNull() }.first()

    private fun getAndUpdateInternal(transform: (InternalLeasesState) -> InternalLeasesState): InternalLeasesState =
        synchronized(stateLock) {
            val before = internalState.value
            val after = transform(before)
            if (after != before) {
                internalState.value = after
                if (after.published != before.published) {
                    mutableState.value = after.published
                }
            }
            before
        }

    private fun beginOwnerRelease(
        owner: String,
        updateOwners: (Map<String, RegisteredDeviceOwner>) -> Map<String, RegisteredDeviceOwner>,
    ): ReleaseTransition {
        val before = getAndUpdateInternal { current ->
            applyOwnerRelease(current, owner, updateOwners(current.published.owners))
        }
        return resolveReleaseTransition(before.published.lease, owner)
    }

    private fun applyOwnerRelease(
        current: InternalLeasesState,
        owner: String,
        nextOwners: Map<String, RegisteredDeviceOwner>,
    ): InternalLeasesState {
        val started = startReleaseLease(current.published.lease, owner)
            ?: return current.copy(published = current.published.copy(owners = nextOwners))
        val remaining = current.tracking.pendingInvalidations.filterNot { it.leaseId == started.leaseId }
        return current.copy(
            published = DeviceControlLeasesState(nextOwners, started),
            tracking = current.tracking.copy(pendingInvalidations = remaining),
        )
    }

    private fun startReleaseLease(lease: DeviceLeaseState?, owner: String): DeviceLeaseState.Releasing? =
        if ((lease is DeviceLeaseState.Held || lease is DeviceLeaseState.Invalidated) && lease.owner == owner) {
            DeviceLeaseState.Releasing(lease.leaseId, lease.owner, lease.generation)
        } else {
            null
        }

    private fun resolveReleaseTransition(beforeLease: DeviceLeaseState?, owner: String): ReleaseTransition {
        val started = startReleaseLease(beforeLease, owner)
        if (started != null) return ReleaseTransition(started = started, existing = null)
        val existing = (beforeLease as? DeviceLeaseState.Releasing)?.takeIf { it.owner == owner }
        return ReleaseTransition(started = null, existing = existing)
    }

    private fun clearAccessRequired(
        owners: Map<String, RegisteredDeviceOwner>,
        owner: String,
    ): Map<String, RegisteredDeviceOwner> {
        val registered = owners[owner] ?: return owners
        if (registered.status !is DeviceOwnerState.NeedsAccess) return owners
        return owners + (owner to registered.copy(status = DeviceOwnerState.Available))
    }

    private fun markStopped(
        owners: Map<String, RegisteredDeviceOwner>,
        owner: String,
    ): Map<String, RegisteredDeviceOwner> {
        val registered = owners[owner] ?: return owners
        return owners + (owner to registered.copy(status = DeviceOwnerState.Stopped))
    }

    private fun applyBeginExecution(
        current: InternalLeasesState,
        owner: String,
        transport: AdbConnectionState,
        requiresSetup: Boolean,
        newLeaseId: String,
    ): InternalLeasesState {
        val registered = current.published.owners[owner] ?: return current
        if (registered.status == DeviceOwnerState.Stopped) return current
        if (transport !is AdbConnectionState.Connected) {
            return recordNeedsAccessIfSetupRequired(current, owner, registered, transport.generation, requiresSetup)
        }
        val claimed = claimExecutionLease(current, owner, transport.generation, newLeaseId) ?: return current
        return current.copy(
            published = current.published.copy(lease = claimed),
            tracking = current.tracking.copy(executingLeaseId = claimed.leaseId),
        )
    }

    private fun recordNeedsAccessIfSetupRequired(
        current: InternalLeasesState,
        owner: String,
        registered: RegisteredDeviceOwner,
        generation: Long,
        requiresSetup: Boolean,
    ): InternalLeasesState {
        if (!requiresSetup) return current
        val updated = registered.copy(status = DeviceOwnerState.NeedsAccess(generation))
        return current.copy(published = current.published.copy(owners = current.published.owners + (owner to updated)))
    }

    private fun claimExecutionLease(
        current: InternalLeasesState,
        owner: String,
        generation: Long,
        newLeaseId: String,
    ): DeviceLeaseState.Held? = when (val lease = current.published.lease) {
        null -> DeviceLeaseState.Held(newLeaseId, owner, generation)
        is DeviceLeaseState.Held -> claimFromHeld(lease, current.tracking, owner, generation, newLeaseId)
        is DeviceLeaseState.Invalidated -> claimFromInvalidated(lease, current.tracking, owner, generation, newLeaseId)
        is DeviceLeaseState.Releasing -> null
    }

    private fun claimFromHeld(
        lease: DeviceLeaseState.Held,
        tracking: InternalLeaseTracking,
        owner: String,
        generation: Long,
        newLeaseId: String,
    ): DeviceLeaseState.Held? {
        if ((lease.owner != owner) or (tracking.executingLeaseId == lease.leaseId)) return null
        val id = if (lease.generation == generation) lease.leaseId else newLeaseId
        return DeviceLeaseState.Held(id, owner, generation)
    }

    private fun claimFromInvalidated(
        lease: DeviceLeaseState.Invalidated,
        tracking: InternalLeaseTracking,
        owner: String,
        generation: Long,
        newLeaseId: String,
    ): DeviceLeaseState.Held? {
        val executing = tracking.executingLeaseId == lease.leaseId
        val cleaningUp = tracking.pendingInvalidations.any { it.leaseId == lease.leaseId }
        val ready = (lease.owner == owner) and !executing and !cleaningUp
        return if (ready) DeviceLeaseState.Held(newLeaseId, owner, generation) else null
    }

    private fun resolveBeginExecution(
        before: InternalLeasesState,
        owner: String,
        transport: AdbConnectionState,
        requiresSetup: Boolean,
        newLeaseId: String,
    ): Result<Pair<DeviceLeaseState.Held, DisplayPolicy>, DeviceError> {
        val registered = before.published.owners[owner] ?: return invalidLeaseOwner()
        if (registered.status == DeviceOwnerState.Stopped) return stoppedAcquireError()
        if (transport !is AdbConnectionState.Connected) return disconnectedAcquireError(requiresSetup)
        val claimed = claimExecutionLease(before, owner, transport.generation, newLeaseId) ?: return busy()
        return Result.Success(claimed to registered.context.policy)
    }

    private fun invalidateLease(lease: DeviceLeaseState?, leaseId: String): DeviceLeaseState.Invalidated? {
        if ((lease !is DeviceLeaseState.Held) || (lease.leaseId != leaseId)) return null
        return DeviceLeaseState.Invalidated(
            leaseId = lease.leaseId,
            owner = lease.owner,
            generation = lease.generation,
        )
    }

    private fun stoppedAcquireError(): Result<Nothing, DeviceError> =
        Result.Failure(DeviceError("cancelled", "Device control was stopped. Send a new message to resume it."))

    private fun disconnectedAcquireError(requiresSetup: Boolean): Result<Nothing, DeviceError> =
        if (!requiresSetup) Result.Failure(DeviceError("adb_disconnected", "Android debugging is reconnecting."))
        else Result.Failure(DeviceError("disconnected", "Connect Android debugging in Settings to use device control."))

    private fun busy(): Result<Nothing, DeviceError> =
        Result.Failure(DeviceError("busy", "Another conversation or command owns device control."))
}
