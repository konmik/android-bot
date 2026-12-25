package com.zoffl.android.bot.stateful.device

import android.os.SystemClock
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.stateful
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
    get() = if (this is AdbInputReply.Session) generation else nonSessionGeneration(this)

private fun nonSessionGeneration(reply: AdbInputReply): Long =
    if (reply is AdbInputReply.Performed) reply.generation else (reply as AdbInputReply.Failed).generation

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

private fun activeOperationOwner(operation: ActiveInputOperation): String =
    if (operation is ActiveInputOperation.SessionLookup) operation.owner else nonLookupOperationOwner(operation)

private fun nonLookupOperationOwner(operation: ActiveInputOperation): String =
    if (operation is ActiveInputOperation.TextEntry) operation.owner else (operation as ActiveInputOperation.EditorAction).owner

private fun activeOperationToken(operation: ActiveInputOperation): String =
    if (operation is ActiveInputOperation.SessionLookup) operation.token else nonLookupOperationToken(operation)

private fun nonLookupOperationToken(operation: ActiveInputOperation): String =
    if (operation is ActiveInputOperation.TextEntry) operation.token else (operation as ActiveInputOperation.EditorAction).token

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
        cancelOperationIfLeaseInvalid(operation, current)
    }

    private fun cancelOperationIfLeaseInvalid(operation: ActiveInputOperation, current: AdbInputMethodState) {
        if (!hasValidLease(operation, current.leases)) {
            sendReplyIfActive(activeOperationId(operation), AdbInputReply.Failed("cancelled", current.generation))
        }
    }

    private fun sendReplyIfActive(operationId: Long, reply: AdbInputReply) {
        val channel = synchronized(replyLock) { pendingReplyIfActive(operationId) }
        if (channel != null) channel.trySend(reply)
    }

    private fun pendingReplyIfActive(operationId: Long): Channel<AdbInputReply>? {
        val active = state.value.activeOperation ?: return null
        return pendingReplyForMatchingId(activeOperationId(active), operationId)
    }

    private fun pendingReplyForMatchingId(activeId: Long, expectedId: Long): Channel<AdbInputReply>? =
        if (activeId == expectedId) pendingReply else null

    private fun hasValidLease(operation: ActiveInputOperation, leases: AdbInputLeasesState): Boolean =
        isInputLeaseValid(leases, activeOperationOwner(operation), activeOperationToken(operation))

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
        validateOperationState(state.value, owner, token, detachedError)?.let { return@withLock it }
        val channel = Channel<AdbInputReply>(1)
        synchronized(replyLock) { pendingReply = channel }
        stateful.update {
            val next = sequence + 1L
            copy(sequence = next, activeOperation = createOperation(next))
        }
        val active = state.value.activeOperation ?: return@withLock AdbInputReply.Failed("cancelled", state.value.generation)
        awaitOperationReply(activeOperationId(active), owner, token, channel)
    }

    private fun validateOperationState(
        current: AdbInputMethodState,
        owner: String,
        token: String,
        detachedError: String,
    ): AdbInputReply.Failed? = when {
        !isInputLeaseValid(current.leases, owner, token) -> AdbInputReply.Failed("cancelled", current.generation)
        !current.editorAttached -> AdbInputReply.Failed(detachedError, current.generation)
        else -> null
    }

    private suspend fun awaitOperationReply(
        id: Long,
        owner: String,
        token: String,
        channel: Channel<AdbInputReply>,
    ): AdbInputReply = try {
        validateOperationState(state.value, owner, token, "stale_input") ?: channel.receive()
    } finally {
        clearPendingOperation(id, channel)
    }

    private fun clearPendingOperation(id: Long, channel: Channel<AdbInputReply>) {
        stateful.update { if (activeOperation?.let(::activeOperationId) == id) copy(activeOperation = null) else this }
        synchronized(replyLock) { if (pendingReply === channel) pendingReply = null }
        channel.close()
    }
}
