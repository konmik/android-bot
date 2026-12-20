package com.zoffl.mybot.stateful.device

import android.os.SystemClock
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class AdbInputLease(val token: String, val expiresAt: Long)

data class AdbInputLeasesState(val leases: Map<String, AdbInputLease> = emptyMap(), val connected: Boolean = false)

fun isInputLeasesIdle(state: AdbInputLeasesState, now: Long = SystemClock.uptimeMillis()): Boolean =
    state.leases.values.none { now < it.expiresAt }

fun isInputLeaseValid(state: AdbInputLeasesState, owner: String, token: String, now: Long = SystemClock.uptimeMillis()): Boolean {
    val lease = state.leases[owner]
    return lease != null && lease.token == token && now < lease.expiresAt
}

sealed interface AdbInputReply {
    data class Session(val session: Long, val generation: Long) : AdbInputReply
    data class Performed(val generation: Long) : AdbInputReply
    data class Failed(
        val error: String,
        val generation: Long,
        val inputStarted: Boolean? = null,
        val hasConnection: Boolean? = null,
        val inputType: Int? = null,
        val packageName: String? = null,
        val displayId: Int? = null,
    ) : AdbInputReply
}

val AdbInputReply.generation: Long
    get() = when (this) {
        is AdbInputReply.Session -> generation
        is AdbInputReply.Performed -> generation
        is AdbInputReply.Failed -> generation
    }

sealed interface ActiveInputOperation {
    data class SessionLookup(
        val id: Long,
        val owner: String,
        val token: String,
        val packageName: String,
        val displayId: Int,
        val afterSession: Long,
    ) : ActiveInputOperation

    data class TextEntry(
        val id: Long,
        val owner: String,
        val token: String,
        val packageName: String,
        val displayId: Int,
        val expectedSession: Long,
        val value: String,
    ) : ActiveInputOperation

    data class EditorAction(
        val id: Long,
        val owner: String,
        val token: String,
        val packageName: String,
        val displayId: Int,
        val expectedSession: Long,
    ) : ActiveInputOperation
}

fun activeOperationId(operation: ActiveInputOperation): Long = when (operation) {
    is ActiveInputOperation.SessionLookup -> operation.id
    is ActiveInputOperation.TextEntry -> operation.id
    is ActiveInputOperation.EditorAction -> operation.id
}

data class PendingKeyboardRecovery(val id: Long, val previous: String)

data class AdbInputMethodState(
    val generation: Long = 0,
    val editorAttached: Boolean = false,
    val activeOperation: ActiveInputOperation? = null,
    val recovery: PendingKeyboardRecovery? = null,
    val sequence: Long = 0L,
    val leases: AdbInputLeasesState = AdbInputLeasesState(),
)

private fun applyConnectionToLeases(current: AdbInputLeasesState, status: AdbConnectionState): AdbInputLeasesState {
    val nowConnected = status is AdbConnectionState.Connected
    return if (current.connected && !nowConnected) current.copy(leases = emptyMap(), connected = false)
    else current.copy(connected = nowConnected)
}

class AdbInputSession(
    private val connection: AdbConnection,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(Job() + dispatchers.io)
    private val operations = Mutex()
    private val stateful: Stateful<AdbInputMethodState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = AdbInputMethodState(
            leases = applyConnectionToLeases(AdbInputLeasesState(), connection.state.value),
        ),
        reduce = { status -> copy(leases = applyConnectionToLeases(leases, status)) },
        combined = connection.state,
    )
    val state: StateFlow<AdbInputMethodState> = stateful.state

    private val replyLock = Any()
    private var pendingReply: Channel<AdbInputReply>? = null

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var wasConnected = connection.state.value is AdbConnectionState.Connected
            connection.state.collect { status ->
                val nowConnected = status is AdbConnectionState.Connected
                if (wasConnected && !nowConnected) {
                    stateful.update { copy(leases = applyConnectionToLeases(leases, status)) }
                    cancelIfLeaseInvalid()
                }
                wasConnected = nowConnected
            }
        }
    }

    fun beginLease(owner: String): AdbInputLease {
        val lease = AdbInputLease(UUID.randomUUID().toString(), SystemClock.uptimeMillis() + 10_000)
        stateful.update { copy(leases = leases.copy(leases = leases.leases + (owner to lease))) }
        cancelIfLeaseInvalid()
        return lease
    }

    fun revokeLease(owner: String, token: String? = null) {
        stateful.update {
            if (token == null || leases.leases[owner]?.token == token) {
                copy(leases = leases.copy(leases = leases.leases - owner))
            } else {
                this
            }
        }
        cancelIfLeaseInvalid()
    }

    private fun cancelIfLeaseInvalid() {
        val current = state.value
        val operation = current.activeOperation ?: return
        if (!hasValidLease(operation, current.leases)) {
            val cancelled = synchronized(replyLock) {
                if (state.value.activeOperation?.let(::activeOperationId) == activeOperationId(operation)) pendingReply else null
            }
            cancelled?.trySend(AdbInputReply.Failed("cancelled", current.generation))
        }
    }

    private fun hasValidLease(operation: ActiveInputOperation, leases: AdbInputLeasesState): Boolean = when (operation) {
        is ActiveInputOperation.SessionLookup -> isInputLeaseValid(leases, operation.owner, operation.token)
        is ActiveInputOperation.TextEntry -> isInputLeaseValid(leases, operation.owner, operation.token)
        is ActiveInputOperation.EditorAction -> isInputLeaseValid(leases, operation.owner, operation.token)
    }

    fun setAttached(attached: Boolean) {
        stateful.update { copy(editorAttached = attached) }
        if (!attached) {
            val channel = synchronized(replyLock) { pendingReply }
            channel?.trySend(AdbInputReply.Failed("stale_input", state.value.generation))
        }
    }

    fun advanceGeneration(): Long {
        stateful.update { copy(generation = generation + 1) }
        return state.value.generation
    }

    fun requestRecovery(previous: String) {
        stateful.update {
            val id = sequence + 1L
            copy(sequence = id, recovery = PendingKeyboardRecovery(id, previous))
        }
    }

    fun requestRecoveryIfIdle(previous: String) {
        val now = SystemClock.uptimeMillis()
        stateful.update {
            if (!isInputLeasesIdle(leases, now)) this
            else {
                val id = sequence + 1L
                copy(sequence = id, recovery = PendingKeyboardRecovery(id, previous))
            }
        }
    }

    fun clearRecovery(id: Long) {
        stateful.update { if (recovery?.id == id) copy(recovery = null) else this }
    }

    fun completeOperation(id: Long, reply: AdbInputReply) {
        val channel = synchronized(replyLock) {
            if (state.value.activeOperation?.let(::activeOperationId) == id) pendingReply else null
        }
        channel?.trySend(reply)
    }

    suspend fun acquireSession(
        owner: String,
        token: String,
        packageName: String,
        displayId: Int,
        afterSession: Long,
    ): AdbInputReply = runOperation(owner, token, detachedError = "input_pending") { id ->
        ActiveInputOperation.SessionLookup(id, owner, token, packageName, displayId, afterSession)
    }

    suspend fun typeText(
        owner: String,
        token: String,
        packageName: String,
        displayId: Int,
        expectedSession: Long,
        value: String,
    ): AdbInputReply = runOperation(owner, token, detachedError = "stale_input") { id ->
        ActiveInputOperation.TextEntry(id, owner, token, packageName, displayId, expectedSession, value)
    }

    suspend fun performEditorAction(
        owner: String,
        token: String,
        packageName: String,
        displayId: Int,
        expectedSession: Long,
    ): AdbInputReply = runOperation(owner, token, detachedError = "stale_input") { id ->
        ActiveInputOperation.EditorAction(id, owner, token, packageName, displayId, expectedSession)
    }

    private suspend fun runOperation(
        owner: String,
        token: String,
        detachedError: String,
        createOperation: (Long) -> ActiveInputOperation,
    ): AdbInputReply = operations.withLock {
        val current = state.value
        if (!isInputLeaseValid(current.leases, owner, token)) return@withLock AdbInputReply.Failed("cancelled", current.generation)
        if (!current.editorAttached) return@withLock AdbInputReply.Failed(detachedError, current.generation)
        val channel = Channel<AdbInputReply>(1)
        synchronized(replyLock) { pendingReply = channel }
        stateful.update {
            val next = sequence + 1L
            copy(sequence = next, activeOperation = createOperation(next))
        }
        val active = state.value.activeOperation ?: return@withLock AdbInputReply.Failed("cancelled", state.value.generation)
        val id = activeOperationId(active)
        try {
            val after = state.value
            if (!isInputLeaseValid(after.leases, owner, token)) return@withLock AdbInputReply.Failed("cancelled", after.generation)
            if (!after.editorAttached) return@withLock AdbInputReply.Failed("stale_input", after.generation)
            channel.receive()
        } finally {
            stateful.update { if (activeOperation?.let(::activeOperationId) == id) copy(activeOperation = null) else this }
            synchronized(replyLock) { if (pendingReply === channel) pendingReply = null }
            channel.close()
        }
    }
}
