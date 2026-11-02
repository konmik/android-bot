package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.result.Result
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DisplayPolicy

data class DeviceOwnerPolicyState(val owners: Map<String, DisplayPolicy> = emptyMap())

class DeviceOwnerPolicies {
    private val mutableState = MutableStateFlow(DeviceOwnerPolicyState())
    val state = mutableState.asStateFlow()

    fun register(policy: DisplayPolicy): String {
        val owner = UUID.randomUUID().toString()
        mutableState.update { it.copy(owners = it.owners + (owner to policy)) }
        return owner
    }

    fun policy(owner: String): Result<DisplayPolicy, DeviceError> = state.value.owners[owner]?.let { Result.Success(it) }
        ?: Result.Failure(DeviceError("invalid_owner", "The conversation is no longer active."))

    fun update(owner: String, policy: DisplayPolicy) {
        mutableState.update { if (owner in it.owners) it.copy(owners = it.owners + (owner to policy)) else it }
    }

    fun remove(owner: String) { mutableState.update { it.copy(owners = it.owners - owner) } }
}
