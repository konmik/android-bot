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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class ConversationDeviceLeasePhase { Registered, Active, Finishing, Closing, Closed }

data class ConversationDeviceLeaseState(val phase: ConversationDeviceLeasePhase = ConversationDeviceLeasePhase.Registered, val requiresAccess: Boolean = false)

private fun deviceLeaseState(phase: ConversationDeviceLeasePhase, device: DeviceState, owner: String) = ConversationDeviceLeaseState(
    phase, phase != ConversationDeviceLeasePhase.Closing && phase != ConversationDeviceLeasePhase.Closed &&
        device is Readiness.Partial && owner in device.state.accessRequiredOwners,
)

class ConversationDeviceLease(
    private val deviceControl: AndroidDeviceControl,
    location: SessionLocation,
    dispatcher: CoroutineDispatcher,
) {
    private val displayPolicy: DisplayPolicy = location.origin.displayPolicy
    private val owner = deviceControl.register(displayPolicy, location.cwd)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val gate = Mutex()
    private var closure: Result<Unit, String>? = null
    private val phase = MutableStateFlow(ConversationDeviceLeasePhase.Registered)
    val state: StateFlow<ConversationDeviceLeaseState> = combine(phase, deviceControl.state) { own, device -> deviceLeaseState(own, device, owner) }
        .stateIn(scope, SharingStarted.Eagerly, deviceLeaseState(phase.value, deviceControl.state.value, owner))

    suspend fun resume(): Result<Unit, String> = gate.withLock {
        if (phase.value != ConversationDeviceLeasePhase.Registered && phase.value != ConversationDeviceLeasePhase.Active) return@withLock Result.Failure("Device control is closing.")
        deviceControl.resume(owner)
        phase.value = ConversationDeviceLeasePhase.Active
        Result.Success(Unit)
    }

    suspend fun finish(): Result<Unit, String> = withContext(NonCancellable) {
        gate.withLock {
            if (phase.value == ConversationDeviceLeasePhase.Closed || phase.value == ConversationDeviceLeasePhase.Closing) return@withLock Result.Success(Unit)
            phase.value = ConversationDeviceLeasePhase.Finishing
            val result = captureResult("Could not release device control.") { deviceControl.finish(owner).join() }
            phase.value = ConversationDeviceLeasePhase.Registered
            result
        }
    }

    suspend fun close(sessionResult: Result<Unit, String>): Result<Unit, String> = withContext(NonCancellable) {
        gate.withLock {
            closure?.let { return@withLock it }
            phase.value = ConversationDeviceLeasePhase.Closing
            val released = captureResult("Could not release device control.") { deviceControl.unregister(owner).join() }
            val result = if (sessionResult is Result.Failure) sessionResult else released
            closure = result
            phase.value = ConversationDeviceLeasePhase.Closed
            state.first { it.phase == ConversationDeviceLeasePhase.Closed }
            scope.cancel()
            result
        }
    }

    fun displayPolicy(): DisplayPolicy = displayPolicy

    fun sessionOwner(): Result<String, String> = if (phase.value == ConversationDeviceLeasePhase.Closing || phase.value == ConversationDeviceLeasePhase.Closed)
        Result.Failure("Device control is closed.") else Result.Success(owner)
}
