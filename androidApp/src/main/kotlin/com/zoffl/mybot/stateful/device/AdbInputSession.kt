package com.zoffl.mybot.stateful.device

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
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
    ioDispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val operations = Mutex()
    private val sequence = AtomicLong(0L)
    private val mutableState = MutableStateFlow(AdbInputMethodState())
    val state: StateFlow<AdbInputMethodState> = mutableState.asStateFlow()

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
                cancelled?.trySend(AdbInputReply.Failed("cancelled", mutableState.value.generation))
            }
        }
    }

    fun setAttached(attached: Boolean) {
        mutableState.update { it.copy(editorAttached = attached) }
        if (!attached) {
            val channel = synchronized(replyLock) { pendingReply }
            channel?.trySend(AdbInputReply.Failed("stale_input", mutableState.value.generation))
        }
    }

    fun advanceGeneration(): Long = mutableState.updateAndGet { it.copy(generation = it.generation + 1) }.generation

    fun requestRecovery(previous: String) {
        val id = sequence.incrementAndGet()
        mutableState.update { it.copy(recovery = PendingKeyboardRecovery(id, previous)) }
    }

    fun clearRecovery(id: Long) {
        mutableState.update { if (it.recovery?.id == id) it.copy(recovery = null) else it }
    }

    fun completeRequest(id: Long, reply: AdbInputReply) {
        val channel = synchronized(replyLock) { if (pendingId == id) pendingReply else null }
        channel?.trySend(reply)
    }

    suspend fun execute(owner: String, token: String, command: AdbInputCommand): AdbInputReply = operations.withLock {
        val current = mutableState.value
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
        mutableState.update { it.copy(activeRequest = PendingInputRequest(id, command)) }
        try {
            if (!isInputLeaseValid(latestLeases, owner, token)) return@withLock AdbInputReply.Failed("cancelled", mutableState.value.generation)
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
            mutableState.update { if (it.activeRequest?.id == id) it.copy(activeRequest = null) else it }
        }
    }
}
