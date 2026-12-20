package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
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
        stateful.update {
            val nextOwner = owners[owner]?.let { registered ->
                when (action) {
                    DeviceOwnerReleaseAction.ClearAccessRequired ->
                        if (registered.status is DeviceOwnerState.NeedsAccess) registered.copy(status = DeviceOwnerState.Available) else registered
                    DeviceOwnerReleaseAction.Remove -> null
                    DeviceOwnerReleaseAction.Stop -> registered.copy(status = DeviceOwnerState.Stopped)
                }
            }
            val nextOwners = if (nextOwner == null) owners - owner else owners + (owner to nextOwner)
            val nextLease = when (val currentLease = lease) {
                is DeviceLeaseState.Held ->
                    if (currentLease.owner == owner) DeviceLeaseState.Releasing(currentLease.leaseId, currentLease.owner, currentLease.generation, token)
                    else currentLease
                is DeviceLeaseState.Invalidated ->
                    if (currentLease.owner == owner) DeviceLeaseState.Releasing(currentLease.leaseId, currentLease.owner, currentLease.generation, token)
                    else currentLease
                is DeviceLeaseState.Releasing, null -> currentLease
            }
            copy(owners = nextOwners, lease = nextLease)
        }
        val after = state.value.lease
        val started = (after as? DeviceLeaseState.Releasing)?.takeIf { it.releaseToken == token }
        return (if (started != null) before else after) to started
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
        stateful.update {
            val registered = owners[owner] ?: return@update this
            if (registered.status == DeviceOwnerState.Stopped) return@update this
            if (transport !is AdbConnectionState.Connected) {
                return@update if (!requiresSetup) this
                else copy(owners = owners + (owner to registered.copy(status = DeviceOwnerState.NeedsAccess(transport.generation))))
            }
            val newId = leaseSequence + 1L
            when (val currentLease = lease) {
                is DeviceLeaseState.Releasing -> this
                is DeviceLeaseState.Held -> {
                    if (currentLease.generation != transport.generation) {
                        copy(lease = DeviceLeaseState.Held(newId, owner, transport.generation), leaseSequence = newId)
                    } else this
                }
                is DeviceLeaseState.Invalidated -> {
                    if (currentLease.owner != owner || !cleanupDone) this
                    else copy(lease = DeviceLeaseState.Held(newId, owner, transport.generation), leaseSequence = newId)
                }
                null -> copy(lease = DeviceLeaseState.Held(newId, owner, transport.generation), leaseSequence = newId)
            }
        }
        val after = state.value
        val registered = after.owners[owner] ?: return invalidOwner()
        if (registered.status == DeviceOwnerState.Stopped) {
            return Result.Failure(DeviceError("cancelled", "Device control was stopped. Send a new message to resume it."))
        }
        if (transport !is AdbConnectionState.Connected) {
            return if (!requiresSetup) Result.Failure(DeviceError("adb_disconnected", "Android debugging is reconnecting."))
            else Result.Failure(DeviceError("disconnected", "Connect Android debugging in Settings to use device control."))
        }
        val currentLease = after.lease
        return if (currentLease is DeviceLeaseState.Held && currentLease.owner == owner && currentLease.generation == transport.generation) {
            Result.Success(currentLease to registered.context.policy)
        } else {
            busy()
        }
    }

    private fun invalidOwner() = Result.Failure(DeviceError("invalid_owner", "The conversation is no longer active."))

    private fun busy() = Result.Failure(DeviceError("busy", "Another conversation or command owns device control."))
}
