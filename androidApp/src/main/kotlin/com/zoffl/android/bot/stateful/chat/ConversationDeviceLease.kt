package com.zoffl.android.bot.stateful.chat

import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.projects.SessionLocation
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.stateful
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ConversationLeasePhase { Registered, Active, Finishing, Closing }

sealed interface ConversationDeviceLeaseState {
    data class Idle(val displayPolicy: DisplayPolicy) : ConversationDeviceLeaseState
    data class Bound(
        val displayPolicy: DisplayPolicy,
        val owner: String,
        val phase: ConversationLeasePhase = ConversationLeasePhase.Registered,
        val requiresAccess: Boolean = false,
    ) : ConversationDeviceLeaseState
    data class Closed(val displayPolicy: DisplayPolicy, val result: Result<Unit, String>) : ConversationDeviceLeaseState
}

val ConversationDeviceLeaseState.displayPolicy: DisplayPolicy
    get() = when (this) {
        is ConversationDeviceLeaseState.Idle -> displayPolicy
        is ConversationDeviceLeaseState.Bound -> displayPolicy
        is ConversationDeviceLeaseState.Closed -> displayPolicy
    }

fun leaseRequiresAccess(state: ConversationDeviceLeaseState): Boolean =
    state is ConversationDeviceLeaseState.Bound && state.phase != ConversationLeasePhase.Closing && state.requiresAccess

private val ACTIVE_LEASE_PHASES = setOf(ConversationLeasePhase.Registered, ConversationLeasePhase.Active)

private fun isActiveLeasePhase(phase: ConversationLeasePhase): Boolean =
    phase in ACTIVE_LEASE_PHASES

private fun activeOwnerOrNull(state: ConversationDeviceLeaseState): String? {
    if (state !is ConversationDeviceLeaseState.Bound) return null
    return boundActiveOwnerOrNull(state)
}

private fun boundActiveOwnerOrNull(state: ConversationDeviceLeaseState.Bound): String? =
    if (isActiveLeasePhase(state.phase)) state.owner else null

private fun applyDeviceState(current: ConversationDeviceLeaseState, device: DeviceState): ConversationDeviceLeaseState =
    if (current is ConversationDeviceLeaseState.Bound && current.phase != ConversationLeasePhase.Closing) {
        current.copy(requiresAccess = device is Readiness.Partial && current.owner in device.state.accessRequiredOwners)
    } else current

class ConversationDeviceLease(
    private val deviceControl: AndroidDeviceControl,
    private val location: SessionLocation,
    private val dispatchers: AppDispatchers,
) {
    private val policy = location.origin.displayPolicy
    private val transitionLock = Any()
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private val stateful: Stateful<ConversationDeviceLeaseState> = stateful(
        scope = scope,
        initial = applyDeviceState(ConversationDeviceLeaseState.Idle(policy), deviceControl.state.value),
        reduce = { device -> applyDeviceState(this, device) },
        combined = deviceControl.state,
    )
    val state: StateFlow<ConversationDeviceLeaseState> = stateful.state

    fun start(): Result<String, String> {
        val current = state.value
        if (current !is ConversationDeviceLeaseState.Idle) return startResultForNonIdle(current)
        val owner = deviceControl.register(policy, location.cwd)
        val device = deviceControl.state.value
        val previous = bindIfIdle(owner, device)
        if (previous !is ConversationDeviceLeaseState.Idle) {
            unregisterDuplicateOwner(owner)
            return startResultForNonIdle(previous)
        }
        return Result.Success(owner)
    }

    private fun startResultForNonIdle(snapshot: ConversationDeviceLeaseState): Result<String, String> {
        val owner = activeOwnerOrNull(snapshot)
        return if (owner != null) Result.Success(owner) else Result.Failure("Device control is closed.")
    }

    private fun bindIfIdle(owner: String, device: DeviceState): ConversationDeviceLeaseState =
        synchronized(transitionLock) {
            val snapshot = state.value
            if (snapshot is ConversationDeviceLeaseState.Idle) {
                stateful.update { bindIdleState(this, owner, device) }
            }
            snapshot
        }

    private fun bindIdleState(
        current: ConversationDeviceLeaseState,
        owner: String,
        device: DeviceState,
    ): ConversationDeviceLeaseState =
        if (current is ConversationDeviceLeaseState.Idle) {
            applyDeviceState(ConversationDeviceLeaseState.Bound(displayPolicy = policy, owner = owner), device)
        } else current

    private fun unregisterDuplicateOwner(owner: String) {
        scope.launch(dispatchers.io) {
            withContext(NonCancellable) {
                captureResult("Unregister duplicate owner.") { deviceControl.unregister(owner) }
            }
        }
    }

    fun resume(): Result<Unit, String> {
        val previous = transitionRegisteredToActive()
        val owner = activeOwnerOrNull(previous) ?: return Result.Failure("Device control is closing.")
        deviceControl.resume(owner)
        return Result.Success(Unit)
    }

    private fun transitionRegisteredToActive(): ConversationDeviceLeaseState =
        synchronized(transitionLock) {
            val snapshot = state.value
            if (isRegisteredBound(snapshot)) {
                stateful.update { activateIfRegistered(this) }
            }
            snapshot
        }

    private fun isRegisteredBound(state: ConversationDeviceLeaseState): Boolean {
        if (state !is ConversationDeviceLeaseState.Bound) return false
        return isPhase(state.phase, ConversationLeasePhase.Registered)
    }

    private fun isPhase(actual: ConversationLeasePhase, expected: ConversationLeasePhase): Boolean =
        actual == expected

    private fun activateIfRegistered(state: ConversationDeviceLeaseState): ConversationDeviceLeaseState {
        if (state !is ConversationDeviceLeaseState.Bound) return state
        return activateBoundIfRegistered(state)
    }

    private fun activateBoundIfRegistered(state: ConversationDeviceLeaseState.Bound): ConversationDeviceLeaseState =
        if (state.phase == ConversationLeasePhase.Registered) state.copy(phase = ConversationLeasePhase.Active) else state

    suspend fun finish(): Result<Unit, String> {
        val owner = beginFinishing() ?: return Result.Success(Unit)
        val result = withContext(NonCancellable) {
            captureResult("Could not release device control.") { deviceControl.finish(owner) }
        }
        completeFinishing(owner)
        return result
    }

    private fun beginFinishing(): String? = synchronized(transitionLock) {
        val owner = activeOwnerOrNull(state.value) ?: return null
        stateful.update { markFinishingIfActive(this) }
        owner
    }

    private fun markFinishingIfActive(state: ConversationDeviceLeaseState): ConversationDeviceLeaseState {
        if (state !is ConversationDeviceLeaseState.Bound) return state
        return markBoundFinishingIfActive(state)
    }

    private fun markBoundFinishingIfActive(state: ConversationDeviceLeaseState.Bound): ConversationDeviceLeaseState =
        if (isActiveLeasePhase(state.phase)) state.copy(phase = ConversationLeasePhase.Finishing) else state

    private fun completeFinishing(finishedOwner: String) {
        synchronized(transitionLock) {
            stateful.update { restoreRegisteredAfterFinish(this, finishedOwner) }
        }
    }

    private fun restoreRegisteredAfterFinish(
        state: ConversationDeviceLeaseState,
        finishedOwner: String,
    ): ConversationDeviceLeaseState {
        if (state !is ConversationDeviceLeaseState.Bound) return state
        return restoreBoundAfterFinish(state, finishedOwner)
    }

    private fun restoreBoundAfterFinish(
        state: ConversationDeviceLeaseState.Bound,
        finishedOwner: String,
    ): ConversationDeviceLeaseState =
        if (isFinishingOwner(state, finishedOwner)) state.copy(phase = ConversationLeasePhase.Registered) else state

    private fun isFinishingOwner(state: ConversationDeviceLeaseState.Bound, finishedOwner: String): Boolean {
        if (state.phase != ConversationLeasePhase.Finishing) return false
        return state.owner == finishedOwner
    }

    suspend fun close(sessionResult: Result<Unit, String>): Result<Unit, String> {
        val previous = beginClosing(sessionResult)
        return finishClosing(previous, sessionResult)
    }

    private fun beginClosing(sessionResult: Result<Unit, String>): ConversationDeviceLeaseState =
        synchronized(transitionLock) {
            val snapshot = state.value
            stateful.update { closingStateFor(this, sessionResult) }
            snapshot
        }

    private fun closingStateFor(
        current: ConversationDeviceLeaseState,
        sessionResult: Result<Unit, String>,
    ): ConversationDeviceLeaseState {
        if (current is ConversationDeviceLeaseState.Idle) return ConversationDeviceLeaseState.Closed(policy, sessionResult)
        return closingNonIdleStateFor(current)
    }

    private fun closingNonIdleStateFor(current: ConversationDeviceLeaseState): ConversationDeviceLeaseState =
        if (current is ConversationDeviceLeaseState.Bound) markBoundClosing(current) else current

    private fun markBoundClosing(current: ConversationDeviceLeaseState.Bound): ConversationDeviceLeaseState =
        if (current.phase == ConversationLeasePhase.Closing) current
        else current.copy(phase = ConversationLeasePhase.Closing, requiresAccess = false)

    private suspend fun finishClosing(
        previous: ConversationDeviceLeaseState,
        sessionResult: Result<Unit, String>,
    ): Result<Unit, String> {
        if (previous is ConversationDeviceLeaseState.Bound) return closeBoundLease(previous, sessionResult)
        return finishNonBoundClosing(previous, sessionResult)
    }

    private fun finishNonBoundClosing(
        previous: ConversationDeviceLeaseState,
        sessionResult: Result<Unit, String>,
    ): Result<Unit, String> {
        if (previous is ConversationDeviceLeaseState.Closed) return previous.result
        scope.cancel()
        return sessionResult
    }

    private suspend fun closeBoundLease(
        previous: ConversationDeviceLeaseState.Bound,
        sessionResult: Result<Unit, String>,
    ): Result<Unit, String> {
        if (previous.phase == ConversationLeasePhase.Closing) {
            val finished = state.first { it is ConversationDeviceLeaseState.Closed } as ConversationDeviceLeaseState.Closed
            return finished.result
        }
        return unregisterAndClose(previous.owner, sessionResult)
    }

    private suspend fun unregisterAndClose(
        owner: String,
        sessionResult: Result<Unit, String>,
    ): Result<Unit, String> {
        val released = withContext(NonCancellable) {
            captureResult("Could not release device control.") { deviceControl.unregister(owner) }
        }
        val result = mergeCloseResult(sessionResult, released)
        synchronized(transitionLock) {
            stateful.update { ConversationDeviceLeaseState.Closed(policy, result) }
        }
        scope.cancel()
        return result
    }

    private fun mergeCloseResult(
        sessionResult: Result<Unit, String>,
        released: Result<Unit, String>,
    ): Result<Unit, String> = if (sessionResult is Result.Failure) sessionResult else released
}
