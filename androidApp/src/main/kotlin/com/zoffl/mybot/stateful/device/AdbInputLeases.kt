package com.zoffl.mybot.stateful.device

import android.os.SystemClock
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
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
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val stateful: Stateful<AdbInputLeasesState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = AdbInputLeasesState(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<AdbInputLeasesState> = stateful.state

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
        stateful.update { copy(leases = leases + (owner to lease)) }
        return lease
    }

    fun revoke(owner: String, token: String? = null) {
        stateful.update {
            if (token == null || leases[owner]?.token == token) copy(leases = leases - owner)
            else this
        }
    }

    fun clear() {
        stateful.update { AdbInputLeasesState() }
    }
}
