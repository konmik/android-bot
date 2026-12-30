package com.zoffl.android.bot.stateful.device

import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

data class HiddenAppOwnersState(val policies: Map<String, DisplayPolicy> = emptyMap())

class HiddenAppOwners {
    private val mutableState = MutableStateFlow(HiddenAppOwnersState())
    val state: StateFlow<HiddenAppOwnersState> = mutableState.asStateFlow()

    fun validateOwner(owner: String): Result<Unit, DeviceError> =
        if (owner.isNotEmpty() && owner.length <= MAX_OWNER_LENGTH) Result.Success(Unit)
        else Result.Failure(DeviceError("adb_failed", "Invalid hidden owner."))

    fun bind(owner: String, policy: DisplayPolicy?): Result<Unit, DeviceError> {
        val valid = validateOwner(owner)
        if (valid is Result.Failure) return valid
        val resolved = policy ?: return Result.Failure(DeviceError("adb_failed", "Invalid display policy."))
        return registerPolicy(owner, resolved)
    }

    fun requirePolicy(owner: String): Result<DisplayPolicy, DeviceError> {
        val valid = validateOwner(owner)
        if (valid is Result.Failure) return valid
        val policy = state.value.policies[owner]
            ?: return Result.Failure(DeviceError("invalid_owner", "Owner is not registered."))
        return Result.Success(policy)
    }

    fun allowsPhysical(owner: String): Boolean =
        state.value.policies[owner] == DisplayPolicy.PhysicalAllowed

    fun clear() {
        mutableState.update { HiddenAppOwnersState() }
    }

    private fun registerPolicy(owner: String, policy: DisplayPolicy): Result<Unit, DeviceError> {
        val previous = mutableState.getAndUpdate { current ->
            if (owner in current.policies) current
            else current.copy(policies = current.policies + (owner to policy))
        }
        val existing = previous.policies[owner]
        return if (existing == null || existing == policy) Result.Success(Unit)
        else Result.Failure(DeviceError("policy_denied", "Owner policy cannot change."))
    }

    private companion object {
        const val MAX_OWNER_LENGTH = 128
    }
}
