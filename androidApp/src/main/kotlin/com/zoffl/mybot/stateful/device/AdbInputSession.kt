package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface AdbInputReply {
    val generation: Long
    data class Session(val session: Long, override val generation: Long) : AdbInputReply
    data class Performed(override val generation: Long) : AdbInputReply
    data class Failed(
        val error: String,
        override val generation: Long,
        val inputStarted: Boolean? = null,
        val hasConnection: Boolean? = null,
        val inputType: Int? = null,
        val packageName: String? = null,
        val displayId: Int? = null,
    ) : AdbInputReply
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

class AdbInputSession(
    private val leases: AdbInputLeases,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val operations = Mutex()
    private val stateful: Stateful<AdbInputMethodState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = AdbInputMethodState(leases = leases.state.value),
        reduce = { snapshot -> copy(leases = snapshot) },
        combined = leases.state,
    )
    val state: StateFlow<AdbInputMethodState> = stateful.state

    private val replyLock = Any()
    private var pendingReply: Channel<AdbInputReply>? = null

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            state.collect { current ->
                val operation = current.activeOperation
                if (operation != null && !hasValidLease(operation, current.leases)) {
                    val cancelled = synchronized(replyLock) {
                        if (state.value.activeOperation?.let(::activeOperationId) == activeOperationId(operation)) pendingReply else null
                    }
                    cancelled?.trySend(AdbInputReply.Failed("cancelled", current.generation))
                }
            }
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
        if (!isInputLeaseValid(leases.state.value, owner, token)) return@withLock AdbInputReply.Failed("cancelled", current.generation)
        if (!current.editorAttached) return@withLock AdbInputReply.Failed(detachedError, current.generation)
        val channel = Channel<AdbInputReply>(1)
        synchronized(replyLock) { pendingReply = channel }
        stateful.update {
            val next = sequence + 1L
            copy(sequence = next, activeOperation = createOperation(next))
        }
        val id = activeOperationId(state.value.activeOperation!!)
        try {
            if (!isInputLeaseValid(leases.state.value, owner, token)) return@withLock AdbInputReply.Failed("cancelled", state.value.generation)
            if (!state.value.editorAttached) return@withLock AdbInputReply.Failed("stale_input", state.value.generation)
            channel.receive()
        } finally {
            stateful.update { if (activeOperation?.let(::activeOperationId) == id) copy(activeOperation = null) else this }
            synchronized(replyLock) { if (pendingReply === channel) pendingReply = null }
            channel.close()
        }
    }
}
