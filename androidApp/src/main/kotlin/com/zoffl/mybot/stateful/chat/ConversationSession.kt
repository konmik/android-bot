package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.runtime.PiSessionGateway
import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.receive
import com.zoffl.mybot.stateful.schedule.PromptDispatch
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Update
import com.zoffl.mybot.util.getOrElse
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ConversationSession(
    private val gateway: PiSessionGateway,
    private val device: ConversationDeviceLease,
    private val dispatcher: CoroutineDispatcher,
    private val origin: ConversationOrigin = ConversationOrigin.OpenChat,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutableState = MutableStateFlow(ConversationState().withDeviceLease(device.state.value))
    val state: StateFlow<ConversationState> = mutableState.asStateFlow()
    private val update: Update<ConversationState> = { mutableState.update(it) }

    init {
        scope.launch {
            device.state.collect { lease -> update { withDeviceLease(lease) } }
        }
        scope.launch {
            state.map { it.status }.distinctUntilChanged().collect { status ->
                if (status is ConversationStatus.Failed || status == ConversationStatus.Closed) {
                    gateway.close()
                    gateway.awaitClosed().getOrElse { fail(it) }
                    device.close()
                    if (status == ConversationStatus.Closed) scope.cancel()
                }
            }
        }
        scope.launch { gateway.events.collect { event -> receive(event) } }
    }

    fun start(directory: File?, savedId: String, cwd: String) {
        val owner = device.workerOwner().getOrElse { fail(it); return }
        gateway.start(directory, savedId, cwd, owner)
    }

    suspend fun send(prompt: String, images: List<ChatImage> = emptyList(), origin: ConversationOrigin = this.origin): Boolean =
        withContext(dispatcher) { sendNow(ChatPrompt(prompt, images.toList()), origin) }

    private fun sendNow(prompt: ChatPrompt, origin: ConversationOrigin): Boolean {
        val current = state.value
        if (current.status != ConversationStatus.Active || current.chat.phase != ChatPhase.Ready || current.chat.agentBusy ||
            current.chat.pendingControl != null || !deviceAvailable() || prompt.text.isBlank() && prompt.images.isEmpty()) return false
        device.resume(origin)
        val requestId = gateway.prompt(prompt).getOrElse { fail(it); return false }
        val submitted = ConversationSubmission(requestId, current.chat, prompt)
        update { copy(submission = submitted, steering = null, lastSubmittedPromptId = requestId, chat = submitted.showIn(chat)) }
        return true
    }

    suspend fun dispatchPrompt(sessionId: String, prompt: String, dispatch: PromptDispatch): Result<Boolean, String> =
        withContext(dispatcher) { dispatch(sessionId) { sendNow(ChatPrompt(prompt, emptyList()), ConversationOrigin.Scheduled) } }

    suspend fun steer(prompt: String, images: List<ChatImage> = emptyList()): Boolean = withContext(dispatcher) {
        val submitted = ChatPrompt(prompt, images.toList())
        val current = state.value
        if (current.status != ConversationStatus.Active || current.chat.phase != ChatPhase.Responding || !current.chat.agentBusy ||
            current.chat.pendingControl != null || current.steering != null || !deviceAvailable() ||
            submitted.text.isBlank() && submitted.images.isEmpty()) return@withContext false
        val requestId = gateway.steer(submitted).getOrElse { fail(it); return@withContext false }
        update { copy(steering = SteeringSubmission(requestId, submitted), chat = chat.copy(error = null, rejectedPrompt = null)) }
        true
    }

    suspend fun control(action: ChatControl): Boolean = withContext(dispatcher) {
        val current = state.value
        val allowed = when (action) {
            ChatControl.Stop -> current.chat.phase == ChatPhase.Responding
            ChatControl.Clear -> current.chat.phase == ChatPhase.Ready && !current.chat.agentBusy && !current.chat.loadingHistory
        }
        if (current.status != ConversationStatus.Active || current.chat.pendingControl != null || !deviceAvailable() || !allowed) return@withContext false
        update { copy(chat = chat.copy(pendingControl = action, error = null)) }
        val response = gateway.control(action).getOrElse { fail(it); return@withContext false }
        val completed = state.first { it.terminal || it.chat.pendingControl != action }
        !completed.terminal && response.success
    }

    suspend fun loadOlder(): Unit = withContext(dispatcher) {
        val current = state.value
        val cursor = current.chat.historyCursor ?: return@withContext
        if (current.status != ConversationStatus.Active || current.chat.loadingHistory || !current.chat.hasOlderMessages ||
            current.chat.pendingControl != null || !deviceAvailable()) return@withContext
        when (val request = gateway.loadHistory(cursor)) {
            is Result.Failure -> update { copy(chat = chat.copy(historyError = request.error)) }
            is Result.Success -> update { copy(chat = chat.copy(loadingHistory = true, historyError = null)) }
        }
    }

    private fun deviceAvailable(): Boolean = device.state.value.phase == ConversationDeviceLeasePhase.Registered ||
        device.state.value.phase == ConversationDeviceLeasePhase.Active

    private suspend fun receive(event: SessionEvent) {
        val current = state.value
        if (current.terminal) return
        if (event.type == "fatal") {
            fail(event.error ?: "The agent session stopped.")
            return
        }
        val controlReply = event.type == "response" && event.command in setOf("abort", "clear")
        if (controlReply && current.chat.pendingControl?.command != event.command) return
        if (current.status == ConversationStatus.Starting && event.type == "response" && !event.success) {
            fail(event.error ?: "Could not connect to the session.")
            return
        }
        val initialized = event.type == "response" && event.command == "get_messages" && event.success
        val observation = current.submission?.takeUnless { controlReply && event.success }?.observe(current.chat, event)
        val received = observation?.chat ?: current.chat.receive(event)
        val steeringReply = current.steering?.takeIf { event.type == "response" && event.command == "steer" && event.id == it.requestId }
        val steered = if (steeringReply != null && !event.success) received.copy(rejectedPrompt = steeringReply.prompt) else received
        val controlled = if (controlReply) steered.copy(pendingControl = null,
            rejectedPrompt = if (event.success && event.command == "clear") null else steered.rejectedPrompt) else steered
        val displayed = if (current.status == ConversationStatus.Starting && !initialized) controlled.copy(phase = ChatPhase.Starting) else controlled
        if (current.chat.phase == ChatPhase.Responding && displayed.phase == ChatPhase.Ready) device.finish()
        if (state.value.terminal) return
        update {
            copy(
                status = if (initialized) ConversationStatus.Active else status,
                chat = displayed.copy(requiresDeviceControlAccess = chat.requiresDeviceControlAccess),
                submission = observation?.submission?.takeUnless { it.complete },
                steering = if (steeringReply != null || controlReply && event.success) null else steering,
            )
        }
    }

    private fun fail(message: String) {
        if (state.value.terminal) return
        update {
            val recovered = submission?.restoreDraft(chat) ?: chat
            copy(status = ConversationStatus.Failed(message), submission = null, steering = null,
                chat = recovered.copy(phase = ChatPhase.Failed, error = message, agentBusy = false, pendingControl = null,
                    requiresDeviceControlAccess = false, activity = PiActivity.Idle, rejectedPrompt = steering?.prompt ?: recovered.rejectedPrompt))
        }
    }

    fun close() {
        scope.launch {
            if (state.value.status == ConversationStatus.Closed) return@launch
            gateway.close()
            update { copy(status = ConversationStatus.Closed, submission = null, steering = null,
                chat = chat.copy(pendingControl = null, requiresDeviceControlAccess = false, rejectedPrompt = steering?.prompt ?: chat.rejectedPrompt)) }
        }
    }

    suspend fun awaitClosed(sessionId: String): Result<Unit, String> = withContext(NonCancellable) {
        state.first { it.terminal }
        gateway.awaitClosed().getOrElse { return@withContext Result.Failure(it) }
        device.awaitClosed()
        Result.Success(Unit)
    }
}
