package com.zoffl.android.bot.stateful.device

import android.os.SystemClock
import com.zoffl.android.bot.gateway.device.AdbInputEvent
import com.zoffl.android.bot.gateway.device.AdbInputGateway
import com.zoffl.android.bot.gateway.device.AdbInputRecoveryStore
import com.zoffl.android.bot.gateway.device.AdbInputReply
import com.zoffl.android.bot.gateway.device.InputRecoveryRecord
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.stateful
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class AdbInputLease(val token: String, val expiresAt: Long)

data class AdbInputLeasesState(
    val leases: Map<String, AdbInputLease> = emptyMap(),
    val connectedGeneration: Long? = null,
)

data class AdbInputMethodState(
    val generation: Long = 0,
    val imeAttached: Boolean = false,
    val leases: AdbInputLeasesState = AdbInputLeasesState(),
)

fun isInputLeasesIdle(state: AdbInputLeasesState, now: Long = SystemClock.uptimeMillis()): Boolean =
    state.leases.values.none { now < it.expiresAt }

fun isInputLeaseValid(
    state: AdbInputLeasesState,
    owner: String,
    token: String,
    now: Long = SystemClock.uptimeMillis(),
): Boolean {
    val lease = state.leases[owner] ?: return false
    return (lease.token == token) and (now < lease.expiresAt)
}

private fun applyConnectionToLeases(current: AdbInputLeasesState, status: AdbConnectionState): AdbInputLeasesState {
    val nextGeneration = if (status is AdbConnectionState.Connected) status.generation else null
    val shouldClear = (current.connectedGeneration != null) and (current.connectedGeneration != nextGeneration)
    return if (shouldClear) AdbInputLeasesState(connectedGeneration = nextGeneration)
    else current.copy(connectedGeneration = nextGeneration)
}

private fun applyConnectionToInputState(
    current: AdbInputMethodState,
    status: AdbConnectionState,
): AdbInputMethodState = current.copy(leases = applyConnectionToLeases(current.leases, status))

private fun applyInputEventToState(
    current: AdbInputMethodState,
    event: AdbInputEvent,
): AdbInputMethodState = when (event) {
    AdbInputEvent.Attached -> current.copy(imeAttached = true)
    AdbInputEvent.Detached -> current.copy(imeAttached = false)
    AdbInputEvent.InputStarted -> current.copy(generation = current.generation + 1, imeAttached = true)
    AdbInputEvent.InputFinished -> current.copy(generation = current.generation + 1)
}

class AdbInputSession(
    connection: AdbConnection,
    private val inputGateway: AdbInputGateway,
    private val recoveryStore: AdbInputRecoveryStore,
    private val dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(Job() + dispatchers.mainImmediate)
    private val recoveryLock = Mutex()
    private val stateful: Stateful<AdbInputMethodState> = stateful(
        scope = scope,
        initial = applyConnectionToInputState(AdbInputMethodState(), connection.state.value),
        reduce = { status -> applyConnectionToInputState(this, status) },
        combined = connection.state,
    )
    val state: StateFlow<AdbInputMethodState> = stateful.state

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            inputGateway.events.collect { event ->
                stateful.update { applyInputEventToState(this, event) }
            }
        }
    }

    fun beginLease(owner: String): AdbInputLease {
        val lease = AdbInputLease(UUID.randomUUID().toString(), SystemClock.uptimeMillis() + 10_000)
        stateful.update {
            copy(leases = leases.copy(leases = leases.leases + (owner to lease)))
        }
        return lease
    }

    fun revokeLease(owner: String, token: String? = null) {
        stateful.update {
            if ((token == null) or (leases.leases[owner]?.token == token)) {
                copy(leases = leases.copy(leases = leases.leases - owner))
            } else {
                this
            }
        }
    }

    suspend fun saveRecovery(previous: String?, enabled: String?): Result<Unit, String> =
        recoveryStore.save(previous, enabled)

    suspend fun clearRecovery(): Result<Unit, String> =
        recoveryStore.clear()

    suspend fun readRecovery(): Result<InputRecoveryRecord, String> =
        recoveryStore.read()

    suspend fun recoverKeyboard(): Result<Unit, String> = recoveryLock.withLock {
        if (!isInputLeasesIdle(state.value.leases)) return@withLock Result.Success(Unit)
        val current = recoveryStore.currentDefaultIme().getOrElse { return@withLock Result.Failure(it) }
        val saved = recoveryStore.read().getOrElse { return@withLock Result.Failure(it) }
        recoverKeyboardIfEligible(current, saved.previous)
    }

    suspend fun acquireSession(
        owner: String,
        token: String,
        packageName: String,
        displayId: Int,
        afterSession: Long,
    ): AdbInputReply = executeInputOperation(owner, token, "input_pending") { generation ->
        inputGateway.acquireSession(generation, packageName, displayId, afterSession)
    }

    suspend fun typeText(
        owner: String,
        token: String,
        packageName: String,
        displayId: Int,
        expectedSession: Long,
        value: String,
    ): AdbInputReply = executeInputOperation(owner, token, "stale_input") { generation ->
        inputGateway.typeText(generation, packageName, displayId, expectedSession, value)
    }

    suspend fun performEditorAction(
        owner: String,
        token: String,
        packageName: String,
        displayId: Int,
        expectedSession: Long,
    ): AdbInputReply = executeInputOperation(owner, token, "stale_input") { generation ->
        inputGateway.performEditorAction(generation, packageName, displayId, expectedSession)
    }

    private suspend fun recoverKeyboardIfEligible(currentIme: String?, previousIme: String): Result<Unit, String> {
        if (!shouldRecoverIme(currentIme, previousIme)) return Result.Success(Unit)
        return withContext(dispatchers.mainImmediate) {
            if (!isInputLeasesIdle(state.value.leases)) return@withContext Result.Success(Unit)
            inputGateway.recoverKeyboard(previousIme)
        }
    }

    private fun shouldRecoverIme(currentIme: String?, previousIme: String): Boolean =
        (currentIme == recoveryStore.expectedImeComponent()) and previousIme.isNotEmpty() and (previousIme != "null")

    private suspend fun executeInputOperation(
        owner: String,
        token: String,
        detachedError: String,
        action: suspend (Long) -> AdbInputReply,
    ): AdbInputReply = withContext(dispatchers.mainImmediate) {
        val snapshot = state.value
        val rejected = rejectInvalidInputSession(snapshot, owner, token, detachedError)
        rejected ?: action(snapshot.generation)
    }

    private fun rejectInvalidInputSession(
        snapshot: AdbInputMethodState,
        owner: String,
        token: String,
        detachedError: String,
    ): AdbInputReply.Failed? = when {
        !isInputLeaseValid(snapshot.leases, owner, token) ->
            AdbInputReply.Failed("cancelled", snapshot.generation)
        !snapshot.imeAttached ->
            AdbInputReply.Failed(detachedError, snapshot.generation)
        else -> null
    }
}
