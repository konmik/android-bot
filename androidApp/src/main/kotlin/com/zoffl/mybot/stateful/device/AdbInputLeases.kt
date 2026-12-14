package com.zoffl.mybot.stateful.device

import android.os.SystemClock
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class AdbInputLease(val token: String, val expiresAt: Long)

data class AdbInputLeasesState(val leases: Map<String, AdbInputLease> = emptyMap())

class AdbInputLeases {
    private val mutableState = MutableStateFlow(AdbInputLeasesState())
    val state: StateFlow<AdbInputLeasesState> = mutableState.asStateFlow()

    fun begin(owner: String): AdbInputLease {
        val lease = AdbInputLease(UUID.randomUUID().toString(), SystemClock.uptimeMillis() + 10000)
        mutableState.update { it.copy(leases = it.leases + (owner to lease)) }
        return lease
    }

    fun revoke(owner: String, token: String? = null) {
        mutableState.update { current ->
            if (token == null || current.leases[owner]?.token == token) current.copy(leases = current.leases - owner)
            else current
        }
    }

    fun clear() {
        mutableState.update { AdbInputLeasesState() }
    }

    fun isIdle(now: Long = SystemClock.uptimeMillis()): Boolean =
        state.value.leases.values.none { now < it.expiresAt }

    fun isValid(owner: String, token: String, now: Long = SystemClock.uptimeMillis()): Boolean {
        val lease = state.value.leases[owner]
        return lease != null && lease.token == token && now < lease.expiresAt
    }
}
