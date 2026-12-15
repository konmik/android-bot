package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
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

data class PendingInputRequest(val id: Long, val command: AdbInputCommand)

data class PendingKeyboardRecovery(val id: Long, val previous: String)

data class AdbInputMethodState(
    val generation: Long = 0,
    val editorAttached: Boolean = false,
    val activeRequest: PendingInputRequest? = null,
    val recovery: PendingKeyboardRecovery? = null,
)

class AdbInputSession(
    private val leases: AdbInputLeases,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val operations = Mutex()
    private val sequence = AtomicLong(0L)
    private val stateful: Stateful<AdbInputMethodState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = AdbInputMethodState(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<AdbInputMethodState> = stateful.state

    @Volatile private var latestLeases: AdbInputLeasesState = leases.state.value
    private val replyLock = Any()
    private var pendingId = 0L
    private var pendingOwner = ""
    private var pendingToken = ""
    private var pendingReply: Channel<AdbInputReply>? = null

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            leases.state.collect { snapshot ->
                latestLeases = snapshot
                val cancelled = synchronized(replyLock) {
                    if (pendingReply != null && !isInputLeaseValid(snapshot, pendingOwner, pendingToken)) pendingReply else null
                }
                cancelled?.trySend(AdbInputReply.Failed("cancelled", state.value.generation))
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
        var next = 0L
        stateful.update {
            next = generation + 1
            copy(generation = next)
        }
        return next
    }

    fun requestRecovery(previous: String) {
        val id = sequence.incrementAndGet()
        stateful.update { copy(recovery = PendingKeyboardRecovery(id, previous)) }
    }

    fun clearRecovery(id: Long) {
        stateful.update { if (recovery?.id == id) copy(recovery = null) else this }
    }

    fun completeRequest(id: Long, reply: AdbInputReply) {
        val channel = synchronized(replyLock) { if (pendingId == id) pendingReply else null }
        channel?.trySend(reply)
    }

    suspend fun execute(owner: String, token: String, command: AdbInputCommand): AdbInputReply = operations.withLock {
        val current = state.value
        if (!isInputLeaseValid(latestLeases, owner, token)) return@withLock AdbInputReply.Failed("cancelled", current.generation)
        if (!current.editorAttached) {
            return@withLock AdbInputReply.Failed(if (command is AdbInputCommand.Session) "input_pending" else "stale_input", current.generation)
        }
        val id = sequence.incrementAndGet()
        val channel = Channel<AdbInputReply>(1)
        synchronized(replyLock) {
            pendingId = id
            pendingOwner = owner
            pendingToken = token
            pendingReply = channel
        }
        stateful.update { copy(activeRequest = PendingInputRequest(id, command)) }
        try {
            if (!isInputLeaseValid(latestLeases, owner, token)) return@withLock AdbInputReply.Failed("cancelled", state.value.generation)
            channel.receive()
        } finally {
            synchronized(replyLock) {
                if (pendingId == id) {
                    pendingId = 0L
                    pendingOwner = ""
                    pendingToken = ""
                    pendingReply = null
                }
            }
            stateful.update { if (activeRequest?.id == id) copy(activeRequest = null) else this }
        }
    }
}
