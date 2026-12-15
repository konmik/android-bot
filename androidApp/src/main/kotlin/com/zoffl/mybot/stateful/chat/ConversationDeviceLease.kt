package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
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
    dispatcher: CoroutineDispatcher,
) {
    private val policy = location.origin.displayPolicy
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutableState = MutableStateFlow<ConversationDeviceLeaseState>(ConversationDeviceLeaseState.Idle(policy))
    val state: StateFlow<ConversationDeviceLeaseState> = mutableState.asStateFlow()

    fun start(): Result<String, String> {
        val current = mutableState.value
        if (current is ConversationDeviceLeaseState.Bound && current.phase in setOf(ConversationLeasePhase.Registered, ConversationLeasePhase.Active)) {
            return Result.Success(current.owner)
        }
        if (current !is ConversationDeviceLeaseState.Idle) return Result.Failure("Device control is closed.")
        val owner = deviceControl.register(policy, location.cwd)
        val prior = mutableState.getAndUpdate { state ->
            if (state is ConversationDeviceLeaseState.Idle) ConversationDeviceLeaseState.Bound(policy, owner) else state
        }
        if (prior !is ConversationDeviceLeaseState.Idle) {
            scope.launch { captureResult("Unregister duplicate owner.") { deviceControl.unregister(owner) } }
            return if (prior is ConversationDeviceLeaseState.Bound && prior.phase in setOf(ConversationLeasePhase.Registered, ConversationLeasePhase.Active)) {
                Result.Success(prior.owner)
            } else Result.Failure("Device control is closed.")
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            deviceControl.state.collect { device ->
                mutableState.update { state ->
                    if (state is ConversationDeviceLeaseState.Bound && state.phase != ConversationLeasePhase.Closing) {
                        state.copy(requiresAccess = device is Readiness.Partial && state.owner in device.state.accessRequiredOwners)
                    } else state
                }
            }
        }
        return Result.Success(owner)
    }

    fun resume(): Result<Unit, String> {
        val previous = mutableState.getAndUpdate { state ->
            if (state is ConversationDeviceLeaseState.Bound && state.phase == ConversationLeasePhase.Registered) {
                state.copy(phase = ConversationLeasePhase.Active)
            } else state
        }
        if (previous !is ConversationDeviceLeaseState.Bound || previous.phase !in setOf(ConversationLeasePhase.Registered, ConversationLeasePhase.Active)) {
            return Result.Failure("Device control is closing.")
        }
        deviceControl.resume(previous.owner)
        return Result.Success(Unit)
    }

    suspend fun finish(): Result<Unit, String> {
        val previous = mutableState.getAndUpdate { state ->
            if (state is ConversationDeviceLeaseState.Bound && state.phase in setOf(ConversationLeasePhase.Registered, ConversationLeasePhase.Active)) {
                state.copy(phase = ConversationLeasePhase.Finishing)
            } else state
        }
        if (previous !is ConversationDeviceLeaseState.Bound || previous.phase !in setOf(ConversationLeasePhase.Registered, ConversationLeasePhase.Active)) {
            return Result.Success(Unit)
        }
        val result = withContext(NonCancellable) {
            captureResult("Could not release device control.") { deviceControl.finish(previous.owner) }
        }
        mutableState.update { state ->
            if (state is ConversationDeviceLeaseState.Bound && state.phase == ConversationLeasePhase.Finishing && state.owner == previous.owner) {
                state.copy(phase = ConversationLeasePhase.Registered)
            } else state
        }
        return result
    }

    suspend fun close(sessionResult: Result<Unit, String>): Result<Unit, String> {
        val previous = mutableState.getAndUpdate { state ->
            when (state) {
                is ConversationDeviceLeaseState.Idle -> ConversationDeviceLeaseState.Closed(policy, sessionResult)
                is ConversationDeviceLeaseState.Bound -> if (state.phase == ConversationLeasePhase.Closing) state else state.copy(phase = ConversationLeasePhase.Closing, requiresAccess = false)
                is ConversationDeviceLeaseState.Closed -> state
            }
        }
        return when (previous) {
            is ConversationDeviceLeaseState.Closed -> previous.result
            is ConversationDeviceLeaseState.Idle -> { scope.cancel(); sessionResult }
            is ConversationDeviceLeaseState.Bound -> {
                if (previous.phase == ConversationLeasePhase.Closing) return sessionResult
                val released = withContext(NonCancellable) {
                    captureResult("Could not release device control.") { deviceControl.unregister(previous.owner) }
                }
                val result = if (sessionResult is Result.Failure) sessionResult else released
                mutableState.update { ConversationDeviceLeaseState.Closed(policy, result) }
                scope.cancel()
                result
            }
        }
    }
}
