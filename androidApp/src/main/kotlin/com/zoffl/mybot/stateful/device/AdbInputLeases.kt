package com.zoffl.mybot.stateful.device

import android.os.SystemClock
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AdbInputLease(val token: String, val expiresAt: Long)

data class AdbInputLeasesState(val leases: Map<String, AdbInputLease> = emptyMap())

fun isInputLeasesIdle(state: AdbInputLeasesState, now: Long = SystemClock.uptimeMillis()): Boolean =
    state.leases.values.none { now < it.expiresAt }

fun isInputLeaseValid(state: AdbInputLeasesState, owner: String, token: String, now: Long = SystemClock.uptimeMillis()): Boolean {
    val lease = state.leases[owner]
    return lease != null && lease.token == token && now < lease.expiresAt
}

class AdbInputLeases(
    connection: AdbConnection,
    ioDispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val mutableState = MutableStateFlow(AdbInputLeasesState())
    val state: StateFlow<AdbInputLeasesState> = mutableState.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var wasConnected = connection.state.value is AdbConnectionState.Connected
            connection.state.collect { status ->
                val connected = status is AdbConnectionState.Connected
                if (wasConnected && !connected) clear()
                wasConnected = connected
            }
        }
    }

    fun begin(owner: String): AdbInputLease {
        val lease = AdbInputLease(UUID.randomUUID().toString(), SystemClock.uptimeMillis() + 10_000)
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
}
