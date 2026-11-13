package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DisplayPolicy

data class DeviceOwnerContext(val policy: DisplayPolicy, val cwd: String? = null)

data class DeviceOwnerPolicyState(val owners: Map<String, DeviceOwnerContext> = emptyMap())

class DeviceOwnerPolicies {
    private val mutableState = MutableStateFlow(DeviceOwnerPolicyState())
    val state = mutableState.asStateFlow()

    fun register(policy: DisplayPolicy, cwd: String? = null): String {
        val owner = UUID.randomUUID().toString()
        mutableState.update { it.copy(owners = it.owners + (owner to DeviceOwnerContext(policy, cwd))) }
        return owner
    }

    fun context(owner: String): Result<DeviceOwnerContext, DeviceError> = state.value.owners[owner]?.let { Result.Success(it) }
        ?: Result.Failure(DeviceError("invalid_owner", "The conversation is no longer active."))

    fun policy(owner: String): Result<DisplayPolicy, DeviceError> = context(owner).map { it.policy }

    fun update(owner: String, policy: DisplayPolicy) {
        mutableState.update { state ->
            val context = state.owners[owner] ?: return@update state
            state.copy(owners = state.owners + (owner to context.copy(policy = policy)))
        }
    }

    fun remove(owner: String) { mutableState.update { it.copy(owners = it.owners - owner) } }
}
