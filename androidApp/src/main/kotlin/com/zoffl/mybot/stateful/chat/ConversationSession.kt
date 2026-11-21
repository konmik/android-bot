package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.runtime.PiSessionGateway
import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.SessionOperation
import com.zoffl.mybot.gateway.runtime.isFatal
import com.zoffl.mybot.gateway.runtime.operation
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private fun conversationState(local: ConversationState, device: ConversationDeviceLeaseState): ConversationState =
    local.copy(chat = local.chat.copy(requiresDeviceControlAccess = !local.terminal && device.requiresAccess))

private fun ConversationState.beginClosing(error: String? = null): ConversationState {
    if (terminal) return this
    val recovered = submission?.restoreDraft(chat) ?: chat
    return copy(status = ConversationStatus.Closing, submission = null, steering = null, controlId = null, chat = recovered.copy(
        phase = if (error == null) ChatPhase.Ready else ChatPhase.Failed,
        error = error ?: recovered.error, agentBusy = false, loadingHistory = false, pendingControl = null,
        activity = PiActivity.Idle, requiresDeviceControlAccess = false, rejectedPrompt = steering?.prompt ?: recovered.rejectedPrompt,
    ))
}

private fun ConversationState.afterEvent(event: SessionEvent): ConversationState {
    if (terminal) return this
    if (event.isFatal) return beginClosing(event.error ?: "The agent session stopped.")
    val operation = event.operation
    val controlReply = operation?.control != null
    if (controlReply && (controlId != event.id || chat.pendingControl != operation?.control)) return this
    if (status == ConversationStatus.Starting && operation != null && !event.success) {
        return beginClosing(event.error ?: "Could not connect to the session.")
    }
    val initialized = operation == SessionOperation.Messages && event.success
    val observation = submission?.takeUnless { controlReply && event.success }?.observe(chat, event)
    val received = observation?.chat ?: chat.receive(event)
    val steeringReply = steering?.takeIf { operation == SessionOperation.Steer && event.id == it.requestId }
    val steered = if (steeringReply != null && !event.success) received.copy(rejectedPrompt = steeringReply.prompt) else received
    val controlled = if (controlReply) steered.copy(pendingControl = null,
        rejectedPrompt = if (event.success && operation == SessionOperation.Clear) null else steered.rejectedPrompt) else steered
    val displayed = if (status == ConversationStatus.Starting && !initialized) controlled.copy(phase = ChatPhase.Starting) else controlled
    return copy(status = if (initialized) ConversationStatus.Active else status, chat = displayed, controlId = controlId.takeUnless { controlReply },
        submission = if (controlReply && event.success) null else observation?.submission?.takeUnless { it.complete },
        steering = if (steeringReply != null || controlReply && event.success) null else steering)
}

class ConversationSession(
    private val gateway: PiSessionGateway,
    private val device: ConversationDeviceLease,
    private val dispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val gate = Mutex()
    private val controlResults = mutableMapOf<String, Result<Unit, String>?>()
    private val local = MutableStateFlow(ConversationState())
    val state: StateFlow<ConversationState> = combine(local, device.state, ::conversationState)
        .stateIn(scope, SharingStarted.Eagerly, conversationState(local.value, device.state.value))

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                gateway.events.collect { receive(it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                fail(error.message ?: "Could not read the conversation.")
            } finally {
                withContext(NonCancellable) {
                    local.update { it.beginClosing("The conversation stopped.") }
                    gateway.close()
                    val closure = device.close(gateway.awaitClosed())
                    local.update { it.copy(status = ConversationStatus.Closed(closure)) }
                    awaitPublished()
                    scope.cancel()
                }
            }
        }
    }

    fun start(directory: File?, savedId: String, cwd: String) {
        val owner = device.workerOwner().getOrElse { fail(it); gateway.close(); return }
        gateway.start(directory, savedId, cwd, owner)
    }

    private suspend fun awaitPublished() {
        state.first { it == conversationState(local.value, device.state.value) }
    }

    fun permitsBackup(): Boolean {
        val current = local.value
        return when (val status = current.status) {
            ConversationStatus.Starting, ConversationStatus.Closing -> false
            is ConversationStatus.Closed -> status.result is Result.Success
            ConversationStatus.Active -> current.chat.phase == ChatPhase.Ready && !current.chat.agentBusy &&
                current.chat.activity == PiActivity.Idle && !current.chat.loadingHistory && current.chat.pendingControl == null &&
                current.submission == null && current.steering == null
        }
    }

    private fun canSend(state: ConversationState): Boolean =
        state.status == ConversationStatus.Active && state.chat.phase == ChatPhase.Ready && !state.chat.agentBusy &&
            !state.chat.loadingHistory && state.chat.pendingControl == null

    suspend fun send(prompt: String, images: List<ChatImage> = emptyList()): Result<Unit, String> = withContext(dispatcher) {
        val unavailable = Result.Failure("The conversation is not ready for a message.")
        if (!canSend(local.value) || prompt.isBlank() && images.isEmpty()) return@withContext unavailable
        val result = gate.withLock {
            val current = local.value
            if (!canSend(current)) return@withLock unavailable
            device.resume().getOrElse { return@withLock Result.Failure(it) }
            val submitted = ChatPrompt(prompt, images.toList())
            val requestId = gateway.prompt(submitted).getOrElse { fail(it); return@withLock Result.Failure(it) }
            val submission = conversationSubmission(requestId, current.chat, submitted)
            local.update { if (it.terminal) it else it.copy(submission = submission, steering = null, lastSubmittedPromptId = requestId, chat = submission.showIn(it.chat)) }
            if (local.value.terminal) Result.Failure("The conversation closed while sending.") else Result.Success(Unit)
        }
        awaitPublished()
        result
    }

    suspend fun steer(prompt: String, images: List<ChatImage> = emptyList()): Result<Unit, String> = withContext(dispatcher) {
        val result = gate.withLock {
            val current = local.value
            if (current.status != ConversationStatus.Active || current.chat.phase != ChatPhase.Responding || !current.chat.agentBusy ||
                current.chat.pendingControl != null || current.steering != null || prompt.isBlank() && images.isEmpty()) return@withLock Result.Failure("The conversation cannot be steered now.")
            val submitted = ChatPrompt(prompt, images.toList())
            val requestId = gateway.steer(submitted).getOrElse { fail(it); return@withLock Result.Failure(it) }
            local.update { if (it.terminal) it else it.copy(steering = SteeringSubmission(requestId, submitted), chat = it.chat.copy(error = null, rejectedPrompt = null)) }
            if (local.value.terminal) Result.Failure("The conversation closed while steering.") else Result.Success(Unit)
        }
        awaitPublished()
        result
    }

    suspend fun control(action: ChatControl): Result<Unit, String> {
        val request = requestControl(action).getOrElse { return Result.Failure(it) }
        return awaitControl(request)
    }

    suspend fun requestControl(action: ChatControl): Result<String, String> = withContext(dispatcher) {
        gate.withLock {
            val current = local.value
            val allowed = when (action) {
                ChatControl.Stop -> current.chat.phase == ChatPhase.Responding
                ChatControl.Clear -> current.chat.phase == ChatPhase.Ready && !current.chat.agentBusy && !current.chat.loadingHistory
            }
            if (current.status != ConversationStatus.Active || current.chat.pendingControl != null || !allowed) return@withContext Result.Failure("The chat control is unavailable.")
            val request = gateway.requestControl(action).getOrElse { fail(it); return@withContext Result.Failure(it) }
            local.update { if (it.terminal) it else it.copy(controlId = request, chat = it.chat.copy(pendingControl = action, error = null)) }
            if (local.value.terminal) return@withContext Result.Failure("The conversation is closed.")
            controlResults[request] = null
            Result.Success(request)
        }
    }

    suspend fun awaitControl(id: String): Result<Unit, String> {
        try {
            local.first { it.terminal || it.controlId != id }
            awaitPublished()
            return gate.withLock {
                val current = local.value
                if (current.terminal) Result.Failure(current.chat.error ?: "The conversation is closed.")
                else controlResults[id] ?: Result.Failure("The chat control is unavailable.")
            }
        } finally {
            withContext(NonCancellable) { gate.withLock { controlResults.remove(id) } }
        }
    }

    suspend fun loadOlder(): Result<Unit, String> = withContext(dispatcher) {
        val result = gate.withLock {
            val current = local.value
            if (current.status != ConversationStatus.Active || current.chat.phase == ChatPhase.Finishing || current.chat.loadingHistory || current.chat.pendingControl != null) return@withLock Result.Failure("History is unavailable now.")
            val cursor = current.chat.historyCursor
            if (cursor == null || !current.chat.hasOlderMessages) return@withLock Result.Success(Unit)
            gateway.loadHistory(cursor).getOrElse { message ->
                local.update { if (it.terminal) it else it.copy(chat = it.chat.copy(historyError = message)) }
                return@withLock Result.Failure(message)
            }
            local.update { if (it.terminal) it else it.copy(chat = it.chat.copy(loadingHistory = true, historyError = null)) }
            Result.Success(Unit)
        }
        awaitPublished()
        result
    }

    private suspend fun receive(event: SessionEvent) {
        val afterCleanup = gate.withLock {
            val current = local.value
            val next = current.afterEvent(event)
            if (next === current) return
            val controlId = current.controlId
            if (controlId != null && event.id == controlId && next.controlId == null && controlResults.containsKey(controlId)) {
                controlResults[controlId] = if (event.success) Result.Success(Unit)
                    else Result.Failure(event.error ?: "The chat control failed.")
            }
            if (current.chat.phase != ChatPhase.Responding || next.chat.phase != ChatPhase.Ready || next.terminal) {
                if (local.compareAndSet(current, next) && next.terminal) gateway.close()
                return
            }
            val finishing = next.copy(controlId = current.controlId,
                chat = next.chat.copy(phase = ChatPhase.Finishing, pendingControl = current.chat.pendingControl))
            if (!local.compareAndSet(current, finishing)) return
            next
        }
        device.finish().getOrElse { fail(it); return }
        local.update { if (it.terminal) it else afterCleanup }
    }

    private fun fail(message: String) {
        local.update { it.beginClosing(message) }
        gateway.close()
    }

    fun close() {
        local.update { it.beginClosing() }
        gateway.close()
    }

    suspend fun awaitClosed(): Result<Unit, String> = withContext(NonCancellable) {
        state.mapNotNull { (it.status as? ConversationStatus.Closed)?.result }.first()
    }
}
