package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.stateful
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
        if (current is ConversationDeviceLeaseState.Bound && current.phase in setOf(ConversationLeasePhase.Registered, ConversationLeasePhase.Active)) {
            return Result.Success(current.owner)
        }
        if (current !is ConversationDeviceLeaseState.Idle) return Result.Failure("Device control is closed.")
        val owner = deviceControl.register(policy, location.cwd)
        val device = deviceControl.state.value
        val previous = synchronized(transitionLock) {
            val snapshot = state.value
            if (snapshot is ConversationDeviceLeaseState.Idle) {
                stateful.update {
                    if (this is ConversationDeviceLeaseState.Idle) {
                        applyDeviceState(ConversationDeviceLeaseState.Bound(displayPolicy = policy, owner = owner), device)
                    } else this
                }
            }
            snapshot
        }
        if (previous !is ConversationDeviceLeaseState.Idle) {
            scope.launch(dispatchers.io) {
                withContext(NonCancellable) {
                    captureResult("Unregister duplicate owner.") { deviceControl.unregister(owner) }
                }
            }
            return if (previous is ConversationDeviceLeaseState.Bound && previous.phase in setOf(ConversationLeasePhase.Registered, ConversationLeasePhase.Active)) {
                Result.Success(previous.owner)
            } else Result.Failure("Device control is closed.")
        }
        return Result.Success(owner)
    }

    fun resume(): Result<Unit, String> {
        val previous = synchronized(transitionLock) {
            val snapshot = state.value
            if (snapshot is ConversationDeviceLeaseState.Bound && snapshot.phase == ConversationLeasePhase.Registered) {
                stateful.update {
                    if (this is ConversationDeviceLeaseState.Bound && phase == ConversationLeasePhase.Registered) {
                        copy(phase = ConversationLeasePhase.Active)
                    } else this
                }
            }
            snapshot
        }
        if (previous !is ConversationDeviceLeaseState.Bound || previous.phase !in setOf(ConversationLeasePhase.Registered, ConversationLeasePhase.Active)) {
            return Result.Failure("Device control is closing.")
        }
        deviceControl.resume(previous.owner)
        return Result.Success(Unit)
    }

    suspend fun finish(): Result<Unit, String> {
        val previous = synchronized(transitionLock) {
            val snapshot = state.value
            if (snapshot is ConversationDeviceLeaseState.Bound && snapshot.phase in setOf(ConversationLeasePhase.Registered, ConversationLeasePhase.Active)) {
                stateful.update {
                    if (this is ConversationDeviceLeaseState.Bound && phase in setOf(ConversationLeasePhase.Registered, ConversationLeasePhase.Active)) {
                        copy(phase = ConversationLeasePhase.Finishing)
                    } else this
                }
            }
            snapshot
        }
        if (previous !is ConversationDeviceLeaseState.Bound || previous.phase !in setOf(ConversationLeasePhase.Registered, ConversationLeasePhase.Active)) {
            return Result.Success(Unit)
        }
        val result = withContext(NonCancellable) {
            captureResult("Could not release device control.") { deviceControl.finish(previous.owner) }
        }
        synchronized(transitionLock) {
            stateful.update {
                if (this is ConversationDeviceLeaseState.Bound && phase == ConversationLeasePhase.Finishing && owner == previous.owner) {
                    copy(phase = ConversationLeasePhase.Registered)
                } else this
            }
        }
        return result
    }

    suspend fun close(sessionResult: Result<Unit, String>): Result<Unit, String> {
        val previous = synchronized(transitionLock) {
            val snapshot = state.value
            stateful.update {
                when (this) {
                    is ConversationDeviceLeaseState.Idle -> ConversationDeviceLeaseState.Closed(policy, sessionResult)
                    is ConversationDeviceLeaseState.Bound -> if (phase == ConversationLeasePhase.Closing) this else copy(phase = ConversationLeasePhase.Closing, requiresAccess = false)
                    is ConversationDeviceLeaseState.Closed -> this
                }
            }
            snapshot
        }
        return when (previous) {
            is ConversationDeviceLeaseState.Closed -> previous.result
            is ConversationDeviceLeaseState.Idle -> { scope.cancel(); sessionResult }
            is ConversationDeviceLeaseState.Bound -> {
                if (previous.phase == ConversationLeasePhase.Closing) {
                    val finished = state.first { it is ConversationDeviceLeaseState.Closed } as ConversationDeviceLeaseState.Closed
                    return finished.result
                }
                val released = withContext(NonCancellable) {
                    captureResult("Could not release device control.") { deviceControl.unregister(previous.owner) }
                }
                val result = if (sessionResult is Result.Failure) sessionResult else released
                synchronized(transitionLock) {
                    stateful.update { ConversationDeviceLeaseState.Closed(policy, result) }
                }
                scope.cancel()
                result
            }
        }
    }
}
