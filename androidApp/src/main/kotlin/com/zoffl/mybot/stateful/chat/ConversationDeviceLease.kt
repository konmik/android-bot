package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ConversationLeasePhase { Registered, Active, Finishing, Closing }

sealed interface ConversationDeviceLeaseState {
    val displayPolicy: DisplayPolicy
    data class Idle(override val displayPolicy: DisplayPolicy) : ConversationDeviceLeaseState
    data class Bound(
        override val displayPolicy: DisplayPolicy,
        val owner: String,
        val phase: ConversationLeasePhase = ConversationLeasePhase.Registered,
        val requiresAccess: Boolean = false,
    ) : ConversationDeviceLeaseState
    data class Closed(override val displayPolicy: DisplayPolicy, val result: Result<Unit, String>) : ConversationDeviceLeaseState
}

fun leaseRequiresAccess(state: ConversationDeviceLeaseState): Boolean =
    state is ConversationDeviceLeaseState.Bound && state.phase != ConversationLeasePhase.Closing && state.requiresAccess

class ConversationDeviceLease(
    private val deviceControl: AndroidDeviceControl,
    private val location: SessionLocation,
    private val dispatchers: AppDispatchers,
) {
    private val policy = location.origin.displayPolicy
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private val stateful: Stateful<ConversationDeviceLeaseState> = stateful(
        scope = scope,
        initial = ConversationDeviceLeaseState.Idle(policy),
        reduce = { device ->
            if (this is ConversationDeviceLeaseState.Bound && phase != ConversationLeasePhase.Closing) {
                copy(requiresAccess = device is Readiness.Partial && owner in device.state.accessRequiredOwners)
            } else this
        },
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
        var prior: ConversationDeviceLeaseState = ConversationDeviceLeaseState.Idle(policy)
        stateful.update {
            prior = this
            if (this is ConversationDeviceLeaseState.Idle) {
                val device = deviceControl.state.value
                ConversationDeviceLeaseState.Bound(
                    displayPolicy = policy,
                    owner = owner,
                    requiresAccess = device is Readiness.Partial && owner in device.state.accessRequiredOwners,
                )
            } else this
        }
        val previous = prior
        if (previous !is ConversationDeviceLeaseState.Idle) {
            scope.launch(dispatchers.io) { captureResult("Unregister duplicate owner.") { deviceControl.unregister(owner) } }
            return if (previous is ConversationDeviceLeaseState.Bound && previous.phase in setOf(ConversationLeasePhase.Registered, ConversationLeasePhase.Active)) {
                Result.Success(previous.owner)
            } else Result.Failure("Device control is closed.")
        }
        return Result.Success(owner)
    }

    fun resume(): Result<Unit, String> {
        var prior: ConversationDeviceLeaseState = ConversationDeviceLeaseState.Idle(policy)
        stateful.update {
            prior = this
            if (this is ConversationDeviceLeaseState.Bound && phase == ConversationLeasePhase.Registered) {
                copy(phase = ConversationLeasePhase.Active)
            } else this
        }
        val previous = prior
        if (previous !is ConversationDeviceLeaseState.Bound || previous.phase !in setOf(ConversationLeasePhase.Registered, ConversationLeasePhase.Active)) {
            return Result.Failure("Device control is closing.")
        }
        deviceControl.resume(previous.owner)
        return Result.Success(Unit)
    }

    suspend fun finish(): Result<Unit, String> {
        var prior: ConversationDeviceLeaseState = ConversationDeviceLeaseState.Idle(policy)
        stateful.update {
            prior = this
            if (this is ConversationDeviceLeaseState.Bound && phase in setOf(ConversationLeasePhase.Registered, ConversationLeasePhase.Active)) {
                copy(phase = ConversationLeasePhase.Finishing)
            } else this
        }
        val previous = prior
        if (previous !is ConversationDeviceLeaseState.Bound || previous.phase !in setOf(ConversationLeasePhase.Registered, ConversationLeasePhase.Active)) {
            return Result.Success(Unit)
        }
        val result = withContext(NonCancellable) {
            captureResult("Could not release device control.") { deviceControl.finish(previous.owner) }
        }
        stateful.update {
            if (this is ConversationDeviceLeaseState.Bound && phase == ConversationLeasePhase.Finishing && owner == previous.owner) {
                copy(phase = ConversationLeasePhase.Registered)
            } else this
        }
        return result
    }

    suspend fun close(sessionResult: Result<Unit, String>): Result<Unit, String> {
        var prior: ConversationDeviceLeaseState = ConversationDeviceLeaseState.Idle(policy)
        stateful.update {
            prior = this
            when (this) {
                is ConversationDeviceLeaseState.Idle -> ConversationDeviceLeaseState.Closed(policy, sessionResult)
                is ConversationDeviceLeaseState.Bound -> if (phase == ConversationLeasePhase.Closing) this else copy(phase = ConversationLeasePhase.Closing, requiresAccess = false)
                is ConversationDeviceLeaseState.Closed -> this
            }
        }
        return when (val previous = prior) {
            is ConversationDeviceLeaseState.Closed -> previous.result
            is ConversationDeviceLeaseState.Idle -> { scope.cancel(); sessionResult }
            is ConversationDeviceLeaseState.Bound -> {
                if (previous.phase == ConversationLeasePhase.Closing) return sessionResult
                val released = withContext(NonCancellable) {
                    captureResult("Could not release device control.") { deviceControl.unregister(previous.owner) }
                }
                val result = if (sessionResult is Result.Failure) sessionResult else released
                stateful.update { ConversationDeviceLeaseState.Closed(policy, result) }
                scope.cancel()
                result
            }
        }
    }
}
