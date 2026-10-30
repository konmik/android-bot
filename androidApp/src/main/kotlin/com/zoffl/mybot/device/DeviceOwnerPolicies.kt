package com.zoffl.mybot.device

import com.zoffl.mybot.result.Result
import java.util.UUID

class DeviceOwnerPolicies {
    private val policies = mutableMapOf<String, DisplayPolicy>()

    @Synchronized
    fun register(policy: DisplayPolicy): String = UUID.randomUUID().toString().also { policies[it] = policy }

    @Synchronized
    fun policy(owner: String): Result<DisplayPolicy, DeviceError> = policies[owner]?.let { Result.Success(it) }
        ?: Result.Failure(DeviceError("invalid_owner", "The conversation is no longer active."))

    @Synchronized
    fun update(owner: String, policy: DisplayPolicy) { if (owner in policies) policies[owner] = policy }

    @Synchronized
    fun remove(owner: String) { policies.remove(owner) }
}
