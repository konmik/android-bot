package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.runtime.AgentConnection
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Update
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ConversationDeviceLeasePhase { Registered, Active, Finishing, Closing, Closed }

data class ConversationDeviceLeaseState(
    val phase: ConversationDeviceLeasePhase = ConversationDeviceLeasePhase.Registered,
    val requiresAccess: Boolean = false,
)

private fun ConversationDeviceLeaseState.withDeviceState(device: DeviceState, owner: String): ConversationDeviceLeaseState = copy(
    requiresAccess = phase != ConversationDeviceLeasePhase.Closing && phase != ConversationDeviceLeasePhase.Closed &&
        device is Readiness.Partial && owner in device.state.accessRequiredOwners,
)

class ConversationDeviceLease(
    private val deviceControl: AndroidDeviceControl,
    origin: ConversationOrigin,
    private val dispatcher: CoroutineDispatcher,
) {
    private val owner = deviceControl.register(origin.displayPolicy)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutableState = MutableStateFlow(ConversationDeviceLeaseState().withDeviceState(deviceControl.state.value, owner))
    val state: StateFlow<ConversationDeviceLeaseState> = mutableState.asStateFlow()
    private val update: Update<ConversationDeviceLeaseState> = { mutableState.update(it) }

    init {
        scope.launch {
            deviceControl.state.collect { device ->
                update { withDeviceState(device, owner) }
            }
        }
    }

    fun resume(origin: ConversationOrigin) {
        if (state.value.phase != ConversationDeviceLeasePhase.Registered && state.value.phase != ConversationDeviceLeasePhase.Active) return
        deviceControl.resume(owner, origin.displayPolicy)
        update {
            if (phase == ConversationDeviceLeasePhase.Registered || phase == ConversationDeviceLeasePhase.Active) copy(phase = ConversationDeviceLeasePhase.Active) else this
        }
    }

    suspend fun finish(): Unit = withContext(NonCancellable + dispatcher) {
        when (state.value.phase) {
            ConversationDeviceLeasePhase.Closing, ConversationDeviceLeasePhase.Closed -> return@withContext
            ConversationDeviceLeasePhase.Finishing -> {
                state.first { it.phase != ConversationDeviceLeasePhase.Finishing }
                return@withContext
            }
            ConversationDeviceLeasePhase.Registered, ConversationDeviceLeasePhase.Active -> Unit
        }
        val released = deviceControl.finish(owner)
        update { copy(phase = ConversationDeviceLeasePhase.Finishing) }
        released.join()
        update {
            if (phase == ConversationDeviceLeasePhase.Finishing) copy(phase = ConversationDeviceLeasePhase.Registered) else this
        }
    }

    suspend fun close(): Unit = withContext(NonCancellable + dispatcher) {
        when (state.value.phase) {
            ConversationDeviceLeasePhase.Closed -> return@withContext
            ConversationDeviceLeasePhase.Closing -> {
                awaitClosed()
                return@withContext
            }
            ConversationDeviceLeasePhase.Registered, ConversationDeviceLeasePhase.Active, ConversationDeviceLeasePhase.Finishing -> Unit
        }
        val released = deviceControl.unregister(owner)
        update { copy(phase = ConversationDeviceLeasePhase.Closing, requiresAccess = false) }
        released.join()
        update { copy(phase = ConversationDeviceLeasePhase.Closed) }
        scope.cancel()
    }

    suspend fun awaitClosed() {
        state.first { it.phase == ConversationDeviceLeasePhase.Closed }
    }

    suspend fun connect(openConnection: suspend (String) -> Result<AgentConnection, String>): Result<AgentConnection, String> = withContext(dispatcher) {
        if (state.value.phase == ConversationDeviceLeasePhase.Closing || state.value.phase == ConversationDeviceLeasePhase.Closed) {
            Result.Failure("The device lease is closed.")
        } else openConnection(owner)
    }
}
