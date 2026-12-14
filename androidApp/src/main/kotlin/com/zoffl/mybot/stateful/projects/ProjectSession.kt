package com.zoffl.mybot.stateful.projects

import android.os.SystemClock
import com.zoffl.mybot.stateful.chat.ChatContent
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.chat.ConversationSessionFactory
import com.zoffl.mybot.stateful.chat.ConversationState
import com.zoffl.mybot.stateful.chat.ConversationStatus
import com.zoffl.mybot.stateful.chat.PiActivity
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class SessionAvailability { Open, Suspended, Deleting, Retired }

class ScheduledTurnReservation

data class ProjectSessionState(
    val id: String,
    val cwd: String,
    val chat: ChatState,
    val activity: ChatPhase? = null,
    val scheduled: Int = 0,
    val pending: Boolean = false,
    val loaded: Boolean = false,
    val closing: Boolean = false,
    val unloading: Boolean = false,
    val availability: SessionAvailability = SessionAvailability.Open,
    val hasConfirmedEmptyHistory: Boolean = false,
)

private data class PendingPrompt(val id: String, val prompt: ChatPrompt, val requestId: String? = null)

private data class ControlRequest(val id: String, val action: ChatControl)

private enum class SessionLoadPhase { Unloaded, Attached, Closing }

private data class SessionLocalState(
    val retained: ChatState,
    val pending: PendingPrompt? = null,
    val rejected: ChatPrompt? = null,
    val scheduledTurns: Set<ScheduledTurnReservation> = emptySet(),
    val activeScheduled: ScheduledTurnReservation? = null,
    val historyRequests: Int = 0,
    val control: ControlRequest? = null,
    val loadPhase: SessionLoadPhase = SessionLoadPhase.Unloaded,
    val unloading: Boolean = false,
    val availability: SessionAvailability = SessionAvailability.Open,
    val touchedAt: Long = 0,
    val failure: String? = null,
)

private val SessionLocalState.loaded: Boolean get() = loadPhase != SessionLoadPhase.Unloaded

private val SessionLocalState.closing: Boolean get() = loadPhase == SessionLoadPhase.Closing

private data class IdleDeadline(val eligible: Boolean, val touchedAt: Long)

private val ProjectSessionState.canUnloadWhenIdle: Boolean
    get() = availability == SessionAvailability.Open && loaded && !closing && !unloading && scheduled == 0 && !pending &&
        activity != ChatPhase.Starting && activity != ChatPhase.Responding && activity != ChatPhase.Finishing

private fun projectSessionState(location: SessionLocation, local: SessionLocalState, native: ConversationState?): ProjectSessionState {
    val current = native?.chat?.takeIf { local.loaded && !local.closing }
    var chat = when {
        current == null -> local.retained
        current.phase == ChatPhase.Starting -> local.retained.copy(phase = ChatPhase.Starting, error = null,
            requiresDeviceControlAccess = current.requiresDeviceControlAccess)
        else -> current.copy(historyPageRevision = local.retained.historyPageRevision + current.historyPageRevision)
    }.copy(cwd = location.cwd)
    local.pending?.takeIf { it.requestId == null || native?.lastSubmittedPromptId != it.requestId }?.let { submission ->
        chat = chat.copy(messages = chat.messages + ChatMessage(ChatRole.User, buildList {
            if (submission.prompt.text.isNotEmpty()) add(ChatContent.Text(submission.prompt.text))
            addAll(submission.prompt.images.map { ChatContent.Image(it) })
        }, id = submission.id))
    }
    local.failure?.let { chat = chat.copy(error = it) }
    local.rejected?.let { chat = chat.copy(rejectedPrompt = it) }
    if (local.historyRequests > 0) chat = chat.copy(loadingHistory = true)
    if (local.control != null) chat = chat.copy(pendingControl = local.control.action)
    val scheduled = local.scheduledTurns.size
    val activity = when {
        local.closing || current?.phase == ChatPhase.Finishing -> ChatPhase.Finishing
        local.pending?.requestId == null && local.pending != null || current?.phase == ChatPhase.Starting -> ChatPhase.Starting
        scheduled > 0 || current?.agentBusy == true || current?.loadingHistory == true ||
            chat.pendingControl != null || current?.phase == ChatPhase.Responding || local.historyRequests > 0 -> ChatPhase.Responding
        local.loaded -> current?.phase
        else -> null
    }
    val hasConfirmedEmptyHistory = native?.status == ConversationStatus.Active && current != null && chat.phase == ChatPhase.Ready &&
        chat.messages.isEmpty() && !chat.hasOlderMessages && !chat.loadingHistory
    return ProjectSessionState(
        id = location.id,
        cwd = location.cwd,
        chat = chat,
        activity = activity,
        scheduled = scheduled,
        pending = local.pending?.let { it.requestId == null } == true || local.historyRequests > 0,
        loaded = local.loaded,
        closing = local.closing,
        unloading = local.unloading,
        availability = local.availability,
        hasConfirmedEmptyHistory = hasConfirmedEmptyHistory,
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectSession(
    private val conversations: ConversationSessionFactory,
    private val dispatcher: CoroutineDispatcher,
    private val location: SessionLocation,
) {
    private class Loaded(val session: ConversationSession, val origin: ConversationOrigin, var observer: Job? = null)

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val gate = Mutex()
    private val backupOwner = Any()
    private val local = MutableStateFlow(SessionLocalState(ChatState(phase = ChatPhase.NotStarted, cwd = location.cwd)))
    private val loaded = MutableStateFlow<Loaded?>(null)
    private val native = loaded.flatMapLatest { it?.session?.state ?: flowOf(null) }
    val state: StateFlow<ProjectSessionState> = combine(local, native) { own, worker -> projectSessionState(location, own, worker) }
        .stateIn(scope, SharingStarted.Eagerly, projectSessionState(location, local.value, null))

    init {
        scope.launch {
            combine(state, local) { current, own ->
                IdleDeadline(current.canUnloadWhenIdle, own.touchedAt)
            }.distinctUntilChanged().collectLatest { deadline ->
                if (deadline.eligible) {
                    delay((600_000L - (SystemClock.elapsedRealtime() - deadline.touchedAt)).coerceAtLeast(0))
                    gate.withLock {
                        val current = snapshot()
                        if (local.value.touchedAt == deadline.touchedAt && current.canUnloadWhenIdle) closeLoaded().getOrElse { publishFailure(it) }
                    }
                }
            }
        }
    }

    private fun snapshot() = projectSessionState(location, local.value, loaded.value?.session?.state?.value)

    fun reserveBackup(): Boolean {
        if (!gate.tryLock(backupOwner)) return false
        val current = local.value
        if (current.closing || current.scheduledTurns.isNotEmpty() || current.historyRequests > 0 || current.control != null ||
            current.pending?.let { it.requestId == null } == true || loaded.value?.session?.permitsBackup() == false) {
            releaseBackup()
            return false
        }
        return true
    }

    fun releaseBackup() = gate.unlock(backupOwner)

    private suspend fun <T> withAdmission(block: suspend () -> Result<T, String>): Result<T, String> = withContext(dispatcher) {
        if (gate.holdsLock(backupOwner)) Result.Failure("A project backup is being captured.") else block()
    }

    private suspend fun awaitPublished() {
        state.first { it == snapshot() }
    }

    private fun touch() {
        val now = SystemClock.elapsedRealtime()
        local.update { it.copy(touchedAt = now) }
    }

    private fun publishFailure(message: String) {
        local.update { it.copy(failure = message) }
    }

    private fun available(): Result<Unit, String> =
        if (local.value.availability == SessionAvailability.Open) Result.Success(Unit) else Result.Failure("The conversation is unavailable.")

    private suspend fun ensureLoaded(origin: ConversationOrigin = location.origin): Result<ConversationSession, String> {
        available().getOrElse { return Result.Failure(it) }
        loaded.value?.let { current ->
            if (!current.session.state.value.terminal && !local.value.closing) return Result.Success(current.session)
            closeLoaded().getOrElse { return Result.Failure(it) }
        }
        currentCoroutineContext().ensureActive()
        val directory = if (location.cwd.startsWith("/projects/")) File(location.cwd.removePrefix("/projects/").substringBefore('/')) else null
        val session = conversations.open(location.copy(origin = origin), directory)
        val resource = Loaded(session, origin)
        local.update { it.copy(loadPhase = SessionLoadPhase.Attached, failure = null, rejected = null,
            retained = it.retained.copy(phase = ChatPhase.Starting, error = null)) }
        loaded.value = resource
        resource.observer = scope.launch {
            session.state.collect { observed ->
                gate.withLock {
                    if (loaded.value !== resource || local.value.closing || local.value.availability != SessionAvailability.Open) return@withLock
                    val pending = local.value.pending
                    if (observed.terminal && pending?.requestId == null && pending != null) {
                        local.update { it.copy(pending = null, rejected = pending.prompt) }
                    } else if (observed.chat.phase == ChatPhase.Ready && pending != null && pending.requestId == null && !observed.chat.agentBusy && !observed.chat.loadingHistory) {
                        when (val sent = session.send(pending.prompt.text, pending.prompt.images)) {
                            is Result.Success -> {
                                val requestId = session.state.value.lastSubmittedPromptId
                                local.update { it.copy(pending = pending.copy(requestId = requestId)) }
                            }
                            is Result.Failure -> local.update { it.copy(pending = null, failure = sent.error, rejected = pending.prompt) }
                        }
                    }
                    if (observed.chat.phase == ChatPhase.Ready && !observed.chat.agentBusy && !observed.chat.loadingHistory) touch()
                }
            }
        }
        touch()
        return Result.Success(session)
    }

    suspend fun open(): Result<Unit, String> = withAdmission {
        val result = gate.withLock {
            ensureLoaded().getOrElse { return@withLock Result.Failure(it) }
            touch()
            Result.Success(Unit)
        }
        awaitPublished()
        result
    }

    suspend fun send(prompt: ChatPrompt): Result<Unit, String> = withAdmission {
        val result = gate.withLock {
            available().getOrElse { return@withLock Result.Failure(it) }
            if (prompt.text.isBlank() && prompt.images.isEmpty()) return@withLock Result.Failure("Enter a message or attach an image.")
            if (local.value.control != null || local.value.scheduledTurns.isNotEmpty() || local.value.pending?.let { it.requestId == null } == true) {
                return@withLock Result.Failure("The conversation has queued work.")
            }
            val accepted = PendingPrompt("pending:${UUID.randomUUID()}", prompt.copy(images = prompt.images.toList()))
            val session = ensureLoaded().getOrElse { return@withLock Result.Failure(it) }
            val result = if (session.state.value.chat.phase == ChatPhase.Starting) {
                local.update { it.copy(pending = accepted, failure = null, rejected = null) }
                Result.Success(Unit)
            } else {
                local.update { it.copy(pending = null) }
                session.send(prompt.text, prompt.images)
            }
            if (result is Result.Success) {
                local.update { it.copy(failure = null, rejected = null) }
                touch()
            }
            result
        }
        awaitPublished()
        result
    }

    suspend fun steer(prompt: ChatPrompt): Result<Unit, String> = withAdmission {
        gate.withLock {
            available().getOrElse { return@withLock Result.Failure(it) }
            if (local.value.control != null) return@withLock Result.Failure("The chat control is in progress.")
            val session = loaded.value?.session ?: return@withLock Result.Failure("The conversation is not running.")
            session.steer(prompt.text, prompt.images).also {
                if (it is Result.Success) touch()
            }
        }
    }

    suspend fun control(action: ChatControl): Result<Unit, String> = withAdmission {
        val session = gate.withLock {
            available().getOrElse { return@withAdmission Result.Failure(it) }
            if (action == ChatControl.Clear) ensureLoaded().getOrElse { return@withAdmission Result.Failure(it) }
            else loaded.value?.session ?: return@withAdmission Result.Failure("The conversation is not running.")
        }
        if (action == ChatControl.Clear) session.state.first { it.terminal || it.chat.phase != ChatPhase.Starting }
        val request = gate.withLock {
            available().getOrElse { return@withAdmission Result.Failure(it) }
            val current = local.value
            if (loaded.value?.session !== session || current.closing) return@withAdmission Result.Failure("The conversation changed.")
            if (current.control != null) return@withAdmission Result.Failure("The chat control is in progress.")
            if (action == ChatControl.Clear && (current.scheduledTurns.isNotEmpty() || current.pending?.requestId == null && current.pending != null)) {
                return@withAdmission Result.Failure("The conversation has queued work.")
            }
            val accepted = session.requestControl(action).getOrElse { return@withAdmission Result.Failure(it) }
            local.update { it.copy(control = ControlRequest(accepted, action)) }
            accepted
        }
        val result = try {
            val response = session.awaitControl(request)
            gate.withLock {
                if (local.value.control?.id != request || loaded.value?.session !== session) return@withLock Result.Failure("The conversation changed.")
                available().getOrElse { return@withLock Result.Failure(it) }
                if (response is Result.Success) {
                    if (action == ChatControl.Clear) {
                        local.update { it.copy(pending = null, failure = null, rejected = null) }
                    }
                    touch()
                }
                response
            }
        } finally {
            withContext(NonCancellable) {
                gate.withLock { local.update { if (it.control?.id == request && loaded.value?.session === session) it.copy(control = null) else it } }
            }
        }
        awaitPublished()
        result
    }

    suspend fun loadOlder(): Result<Unit, String> = withAdmission {
        var reserved = false
        try {
            val session = gate.withLock {
                available().getOrElse { return@withAdmission Result.Failure(it) }
                if (local.value.control != null) return@withAdmission Result.Failure("The chat control is in progress.")
                if (local.value.activeScheduled != null) return@withAdmission Result.Failure("A scheduled turn is running.")
                local.update { it.copy(historyRequests = it.historyRequests + 1) }
                reserved = true
                ensureLoaded().getOrElse { return@withAdmission Result.Failure(it) }
            }
            session.state.first { it.terminal || it.chat.phase != ChatPhase.Starting }
            gate.withLock {
                available().getOrElse { return@withLock Result.Failure(it) }
                if (loaded.value?.session !== session || local.value.activeScheduled != null) return@withLock Result.Failure("The conversation changed.")
                session.loadOlder().also { if (it is Result.Success) touch() }
            }
        } finally {
            if (reserved) withContext(NonCancellable) { gate.withLock { local.update { it.copy(historyRequests = it.historyRequests - 1) } } }
        }
    }

    suspend fun reserveScheduled(): Result<ScheduledTurnReservation, String> = withAdmission {
        val result = gate.withLock {
            available().getOrElse { return@withLock Result.Failure(it) }
            if (local.value.unloading) return@withLock Result.Failure("The conversation is unavailable.")
            val reservation = ScheduledTurnReservation()
            local.update { it.copy(scheduledTurns = it.scheduledTurns + reservation) }
            Result.Success(reservation)
        }
        if (result is Result.Success) awaitPublished()
        result
    }

    private fun requireScheduled(reservation: ScheduledTurnReservation): Result<Unit, String> {
        available().getOrElse { return Result.Failure(it) }
        if (reservation !in local.value.scheduledTurns || local.value.unloading) return Result.Failure("The conversation is unavailable.")
        return Result.Success(Unit)
    }

    suspend fun startScheduledTurn(reservation: ScheduledTurnReservation, prompt: String): Result<Unit, String> = withAdmission {
        var session = gate.withLock {
            requireScheduled(reservation).getOrElse { return@withAdmission Result.Failure(it) }
            val existing = loaded.value?.session
            val ready = ensureLoaded(ConversationOrigin.Scheduled).getOrElse { return@withAdmission Result.Failure(it) }
            if (ready !== existing) local.update { it.copy(activeScheduled = reservation) }
            ready
        }
        awaitIdle(session)
        gate.withLock {
            requireScheduled(reservation).getOrElse { return@withAdmission Result.Failure(it) }
            if (loaded.value?.session !== session || session.state.value.terminal) {
                return@withAdmission Result.Failure(session.state.value.chat.error ?: "The conversation stopped.")
            }
            if (loaded.value?.origin?.displayPolicy != ConversationOrigin.Scheduled.displayPolicy) {
                closeLoaded().getOrElse { return@withAdmission Result.Failure(it) }
                session = ensureLoaded(ConversationOrigin.Scheduled).getOrElse { return@withAdmission Result.Failure(it) }
                local.update { it.copy(activeScheduled = reservation) }
            }
        }
        awaitIdle(session)
        val clear = gate.withLock {
            requireScheduled(reservation).getOrElse { return@withAdmission Result.Failure(it) }
            if (loaded.value?.session !== session || session.state.value.terminal) {
                return@withAdmission Result.Failure(session.state.value.chat.error ?: "The conversation stopped.")
            }
            currentCoroutineContext().ensureActive()
            local.update { it.copy(activeScheduled = reservation) }
            session.requestControl(ChatControl.Clear).getOrElse { return@withAdmission Result.Failure(it) }
        }
        session.awaitControl(clear).getOrElse { return@withAdmission Result.Failure(it) }
        val sent = gate.withLock {
            requireScheduled(reservation).getOrElse { return@withLock Result.Failure(it) }
            if (loaded.value?.session !== session || local.value.activeScheduled !== reservation) {
                return@withLock Result.Failure("The conversation changed.")
            }
            currentCoroutineContext().ensureActive()
            session.send(prompt)
        }
        awaitPublished()
        sent
    }

    suspend fun finishScheduled(reservation: ScheduledTurnReservation): Result<Unit, String> = withContext(NonCancellable + dispatcher) {
        val result = gate.withLock {
            var failure: String? = null
            if (local.value.activeScheduled === reservation) {
                closeLoaded().getOrElse { message ->
                    publishFailure(message)
                    failure = message
                }
                local.update { it.copy(activeScheduled = null) }
            }
            local.update { it.copy(scheduledTurns = it.scheduledTurns - reservation) }
            touch()
            failure?.let { Result.Failure(it) } ?: Result.Success(Unit)
        }
        awaitPublished()
        result
    }

    private suspend fun awaitIdle(session: ConversationSession) {
        combine(session.state, local) { current, own ->
            current.terminal || current.chat.phase == ChatPhase.Ready && !current.chat.agentBusy && !current.chat.loadingHistory &&
                current.chat.pendingControl == null && own.control == null && own.pending?.let { it.requestId == null } != true && own.historyRequests == 0
        }.first { it }
    }

    private suspend fun closeLoaded(): Result<Unit, String> = withContext(NonCancellable) {
        val resource = loaded.value ?: return@withContext Result.Success(Unit)
        val displayed = snapshot().chat
        val unsent = local.value.pending?.takeIf { it.requestId == null }
        local.update { own -> own.copy(loadPhase = SessionLoadPhase.Closing, retained = displayed.copy(
            phase = when (displayed.phase) {
                ChatPhase.Starting, ChatPhase.Responding, ChatPhase.Finishing -> ChatPhase.Ready
                else -> displayed.phase
            },
            agentBusy = false, loadingHistory = false, pendingControl = null, activity = PiActivity.Idle,
            requiresDeviceControlAccess = false, messages = displayed.messages.filterNot { it.id == unsent?.id },
            rejectedPrompt = unsent?.prompt ?: displayed.rejectedPrompt), pending = null, control = null) }
        resource.observer?.cancel()
        resource.session.close()
        val result = resource.session.awaitClosed()
        val rejected = resource.session.state.value.chat.rejectedPrompt
        if (result is Result.Failure) {
            local.update { it.copy(failure = result.error, retained = it.retained.copy(error = result.error)) }
            return@withContext result
        }
        loaded.value = null
        local.update { it.copy(loadPhase = SessionLoadPhase.Unloaded, rejected = rejected ?: it.rejected,
            retained = it.retained.copy(rejectedPrompt = rejected ?: it.retained.rejectedPrompt)) }
        result
    }

    suspend fun markDeleting() = gate.withLock {
        if (local.value.availability != SessionAvailability.Retired) local.update { it.copy(availability = SessionAvailability.Deleting) }
    }

    suspend fun restore() = gate.withLock {
        if (local.value.availability == SessionAvailability.Deleting) local.update { it.copy(availability = SessionAvailability.Open) }
    }

    suspend fun suspendAdmission() = gate.withLock {
        if (local.value.availability == SessionAvailability.Open) local.update { it.copy(availability = SessionAvailability.Suspended) }
    }

    suspend fun resumeAdmission() = gate.withLock {
        if (local.value.availability == SessionAvailability.Suspended) local.update { it.copy(availability = SessionAvailability.Open) }
    }

    suspend fun unload(): Result<Unit, String> = withContext(NonCancellable + dispatcher) {
        gate.withLock { local.update { it.copy(unloading = true) } }
        try {
            local.first { it.scheduledTurns.isEmpty() }
            gate.withLock { closeLoaded() }
        } finally {
            gate.withLock { local.update { it.copy(unloading = false) } }
        }
    }

    suspend fun retire(): Result<Unit, String> {
        gate.withLock { local.update { it.copy(availability = SessionAvailability.Retired) } }
        val result = unload()
        state.first { it.availability == SessionAvailability.Retired && (result is Result.Failure || !it.loaded && !it.closing) }
        scope.cancel()
        return result
    }
}
