package com.zoffl.android.bot.stateful.device

import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.stateful
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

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
        val leaseId: Long,
        val owner: String,
        val generation: Long,
    ) : DeviceLeaseState

    data class Invalidated(
        val leaseId: Long,
        val owner: String,
        val generation: Long,
        val invalidationToken: String? = null,
    ) : DeviceLeaseState

    data class Releasing(
        val leaseId: Long,
        val owner: String,
        val generation: Long,
        val releaseToken: String? = null,
    ) : DeviceLeaseState
}

val DeviceLeaseState.leaseId: Long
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

enum class DeviceOwnerReleaseAction { ClearAccessRequired, Remove, Stop }

data class DeviceControlLeasesState(
    val owners: Map<String, RegisteredDeviceOwner> = emptyMap(),
    val lease: DeviceLeaseState? = null,
    val leaseSequence: Long = 0L,
    val activeOperationLeaseId: Long? = null,
)

class DeviceControlLeases(dispatchers: AppDispatchers) {
    private val stateful: Stateful<DeviceControlLeasesState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = DeviceControlLeasesState(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<DeviceControlLeasesState> = stateful.state

    fun register(owner: String, policy: DisplayPolicy, cwd: String?) {
        stateful.update {
            copy(owners = owners + (owner to RegisteredDeviceOwner(DeviceOwnerContext(policy, cwd))))
        }
    }

    fun ownerContext(owner: String): Result<DeviceOwnerContext, DeviceError> =
        state.value.owners[owner]?.let { Result.Success(it.context) } ?: invalidOwner()

    fun resume(owner: String, policy: DisplayPolicy?) {
        stateful.update {
            val registered = owners[owner] ?: return@update this
            val updated = if (policy != null) registered.context.copy(policy = policy) else registered.context
            copy(owners = owners + (owner to registered.copy(context = updated, status = DeviceOwnerState.Available)))
        }
    }

    fun activeLeaseOwner(): String? = when (val lease = state.value.lease) {
        is DeviceLeaseState.Held -> lease.owner
        is DeviceLeaseState.Invalidated -> lease.owner
        else -> null
    }

    fun ownerStatus(owner: String, connected: Boolean): Result<DeviceOwnerStatus, DeviceError> {
        val snapshot = state.value
        val registered = snapshot.owners[owner] ?: return invalidOwner()
        val activeOwner = when (val lease = snapshot.lease) {
            is DeviceLeaseState.Held -> lease.owner
            is DeviceLeaseState.Invalidated -> lease.owner
            else -> null
        }
        return Result.Success(
            DeviceOwnerStatus(
                connected = connected,
                active = activeOwner != null,
                owned = activeOwner == owner,
                stopped = registered.status == DeviceOwnerState.Stopped,
            ),
        )
    }

    fun invalidate(held: DeviceLeaseState.Held): Boolean {
        val token = UUID.randomUUID().toString()
        stateful.update {
            if (lease == held) copy(lease = DeviceLeaseState.Invalidated(held.leaseId, held.owner, held.generation, token))
            else this
        }
        val current = state.value.lease
        return current is DeviceLeaseState.Invalidated && current.invalidationToken == token
    }

    fun beginRelease(owner: String, action: DeviceOwnerReleaseAction): Pair<DeviceLeaseState?, DeviceLeaseState.Releasing?> {
        val token = UUID.randomUUID().toString()
        val before = state.value.lease
        stateful.update { applyBeginRelease(this, owner, action, token) }
        val after = state.value.lease
        val started = (after as? DeviceLeaseState.Releasing)?.takeIf { it.releaseToken == token }
        return (if (started != null) before else after) to started
    }

    private fun applyBeginRelease(
        current: DeviceControlLeasesState,
        owner: String,
        action: DeviceOwnerReleaseAction,
        token: String,
    ): DeviceControlLeasesState = current.copy(
        owners = updateOwnersForRelease(current.owners, owner, action),
        lease = releaseLeaseForOwner(current.lease, owner, token),
    )

    private fun updateOwnersForRelease(
        owners: Map<String, RegisteredDeviceOwner>,
        owner: String,
        action: DeviceOwnerReleaseAction,
    ): Map<String, RegisteredDeviceOwner> {
        val registered = owners[owner] ?: return owners
        val nextOwner = nextOwnerForRelease(registered, action)
        return if (nextOwner == null) owners - owner else owners + (owner to nextOwner)
    }

    private fun nextOwnerForRelease(
        registered: RegisteredDeviceOwner,
        action: DeviceOwnerReleaseAction,
    ): RegisteredDeviceOwner? = when (action) {
        DeviceOwnerReleaseAction.ClearAccessRequired -> clearAccessRequired(registered)
        DeviceOwnerReleaseAction.Remove -> null
        DeviceOwnerReleaseAction.Stop -> registered.copy(status = DeviceOwnerState.Stopped)
    }

    private fun clearAccessRequired(registered: RegisteredDeviceOwner): RegisteredDeviceOwner =
        if (registered.status is DeviceOwnerState.NeedsAccess) registered.copy(status = DeviceOwnerState.Available) else registered

    private fun releaseLeaseForOwner(
        lease: DeviceLeaseState?,
        owner: String,
        token: String,
    ): DeviceLeaseState? {
        if (lease == null || lease is DeviceLeaseState.Releasing) return lease
        if (lease.owner != owner) return lease
        return DeviceLeaseState.Releasing(lease.leaseId, lease.owner, lease.generation, token)
    }

    fun finishRelease(target: DeviceLeaseState.Releasing) {
        stateful.update { if (lease == target) copy(lease = null) else this }
    }

    fun setActiveOperationLease(leaseId: Long) {
        stateful.update { copy(activeOperationLeaseId = leaseId) }
    }

    fun acquire(
        owner: String,
        transport: AdbConnectionState,
        requiresSetup: Boolean,
        cleanupDone: Boolean,
    ): Result<Pair<DeviceLeaseState.Held, DisplayPolicy>, DeviceError> {
        stateful.update { applyAcquire(this, owner, transport, requiresSetup, cleanupDone) }
        return resolveAcquireResult(state.value, owner, transport, requiresSetup)
    }

    private fun applyAcquire(
        current: DeviceControlLeasesState,
        owner: String,
        transport: AdbConnectionState,
        requiresSetup: Boolean,
        cleanupDone: Boolean,
    ): DeviceControlLeasesState {
        val registered = current.owners[owner] ?: return current
        if (registered.status == DeviceOwnerState.Stopped) return current
        if (transport !is AdbConnectionState.Connected) {
            return recordNeedsAccessIfSetupRequired(current, owner, registered, transport.generation, requiresSetup)
        }
        return acquireConnectedLease(current, owner, transport.generation, cleanupDone)
    }

    private fun recordNeedsAccessIfSetupRequired(
        current: DeviceControlLeasesState,
        owner: String,
        registered: RegisteredDeviceOwner,
        generation: Long,
        requiresSetup: Boolean,
    ): DeviceControlLeasesState {
        if (!requiresSetup) return current
        val updated = registered.copy(status = DeviceOwnerState.NeedsAccess(generation))
        return current.copy(owners = current.owners + (owner to updated))
    }

    private fun acquireConnectedLease(
        current: DeviceControlLeasesState,
        owner: String,
        generation: Long,
        cleanupDone: Boolean,
    ): DeviceControlLeasesState {
        if (!canClaimLease(current.lease, owner, generation, cleanupDone)) return current
        val newId = current.leaseSequence + 1L
        return current.copy(lease = DeviceLeaseState.Held(newId, owner, generation), leaseSequence = newId)
    }

    private fun canClaimLease(
        lease: DeviceLeaseState?,
        owner: String,
        generation: Long,
        cleanupDone: Boolean,
    ): Boolean = when (lease) {
        null -> true
        is DeviceLeaseState.Held -> lease.generation != generation
        is DeviceLeaseState.Invalidated -> canReclaimInvalidated(lease, owner, cleanupDone)
        else -> false
    }

    private fun canReclaimInvalidated(
        lease: DeviceLeaseState.Invalidated,
        owner: String,
        cleanupDone: Boolean,
    ): Boolean = lease.owner == owner && cleanupDone

    private fun resolveAcquireResult(
        after: DeviceControlLeasesState,
        owner: String,
        transport: AdbConnectionState,
        requiresSetup: Boolean,
    ): Result<Pair<DeviceLeaseState.Held, DisplayPolicy>, DeviceError> {
        val registered = after.owners[owner] ?: return invalidOwner()
        if (registered.status == DeviceOwnerState.Stopped) {
            return Result.Failure(DeviceError("cancelled", "Device control was stopped. Send a new message to resume it."))
        }
        if (transport !is AdbConnectionState.Connected) return disconnectedAcquireError(requiresSetup)
        return matchHeldLease(after.lease, owner, transport.generation, registered.context.policy)
    }

    private fun disconnectedAcquireError(requiresSetup: Boolean): Result<Nothing, DeviceError> =
        if (!requiresSetup) Result.Failure(DeviceError("adb_disconnected", "Android debugging is reconnecting."))
        else Result.Failure(DeviceError("disconnected", "Connect Android debugging in Settings to use device control."))

    private fun matchHeldLease(
        lease: DeviceLeaseState?,
        owner: String,
        generation: Long,
        policy: DisplayPolicy,
    ): Result<Pair<DeviceLeaseState.Held, DisplayPolicy>, DeviceError> =
        if (lease is DeviceLeaseState.Held && lease.owner == owner && lease.generation == generation) {
            Result.Success(lease to policy)
        } else {
            busy()
        }

    private fun invalidOwner() = Result.Failure(DeviceError("invalid_owner", "The conversation is no longer active."))

    private fun busy() = Result.Failure(DeviceError("busy", "Another conversation or command owns device control."))
}
