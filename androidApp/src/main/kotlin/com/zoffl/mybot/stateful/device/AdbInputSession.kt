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

sealed interface AdbInputCommand {
    data class Session(val packageName: String, val displayId: Int, val afterSession: Long) : AdbInputCommand
    data class Type(val packageName: String, val displayId: Int, val expectedSession: Long, val value: String) : AdbInputCommand
    data class EditorAction(val packageName: String, val displayId: Int, val expectedSession: Long) : AdbInputCommand
}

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

data class PendingInputRequest(
    val id: Long,
    val command: AdbInputCommand,
    val owner: String,
    val token: String,
)

data class PendingKeyboardRecovery(val id: Long, val previous: String)

data class AdbInputMethodState(
    val generation: Long = 0,
    val editorAttached: Boolean = false,
    val activeRequest: PendingInputRequest? = null,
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
                val request = current.activeRequest
                if (request != null && !isInputLeaseValid(current.leases, request.owner, request.token)) {
                    val cancelled = synchronized(replyLock) {
                        if (state.value.activeRequest?.id == request.id) pendingReply else null
                    }
                    cancelled?.trySend(AdbInputReply.Failed("cancelled", current.generation))
                }
            }
        }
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

    fun completeRequest(id: Long, reply: AdbInputReply) {
        val channel = synchronized(replyLock) { if (state.value.activeRequest?.id == id) pendingReply else null }
        channel?.trySend(reply)
    }

    suspend fun execute(owner: String, token: String, command: AdbInputCommand): AdbInputReply = operations.withLock {
        val current = state.value
        if (!isInputLeaseValid(leases.state.value, owner, token)) return@withLock AdbInputReply.Failed("cancelled", current.generation)
        if (!current.editorAttached) {
            return@withLock AdbInputReply.Failed(if (command is AdbInputCommand.Session) "input_pending" else "stale_input", current.generation)
        }
        val channel = Channel<AdbInputReply>(1)
        synchronized(replyLock) { pendingReply = channel }
        stateful.update {
            val next = sequence + 1L
            copy(sequence = next, activeRequest = PendingInputRequest(next, command, owner, token))
        }
        val id = state.value.activeRequest!!.id
        try {
            if (!isInputLeaseValid(leases.state.value, owner, token)) return@withLock AdbInputReply.Failed("cancelled", state.value.generation)
            if (!state.value.editorAttached) return@withLock AdbInputReply.Failed("stale_input", state.value.generation)
            channel.receive()
        } finally {
            stateful.update { if (activeRequest?.id == id) copy(activeRequest = null) else this }
            synchronized(replyLock) { if (pendingReply === channel) pendingReply = null }
        }
    }
}
