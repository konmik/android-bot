package com.zoffl.android.bot.stateful.projects

import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.stateful.chat.ConversationOrigin
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.stateful.chat.withData
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

interface SessionWorkerHandle {
    fun origin(): ConversationOrigin
    suspend fun <T> withGate(block: suspend () -> T): T
    suspend fun steer(prompt: ChatPrompt): Result<Unit, String>
    suspend fun stop(): Result<Unit, String>
    suspend fun clear(): Result<Unit, String>
    suspend fun loadHistory(cursor: String): Result<Unit, String>
    fun closeGateway()
    suspend fun finishDevice(): Result<Unit, String>
}

interface SessionCommandHost {
    fun currentDetails(): ProjectSessionDetails
    fun updateDetails(transform: (ProjectSessionDetails) -> ProjectSessionDetails): Pair<ProjectSessionDetails, ProjectSessionState>
    fun touch()
    fun publishFailure(message: String)
    fun available(): Result<Unit, String>
    fun emitRejected(prompt: ChatPrompt)
    fun failWorker(worker: SessionWorkerHandle, message: String)
    fun currentActiveWorker(): SessionWorkerHandle?
    fun isCurrentWorker(worker: SessionWorkerHandle): Boolean
    fun isWorkerChangedOrTerminal(worker: SessionWorkerHandle, phase: SessionWorkerPhase): Boolean
    fun launchOnScope(block: suspend () -> Unit)
    suspend fun <T> withAdmission(block: suspend () -> Result<T, String>): Result<T, String>
    suspend fun <T> withGate(block: suspend () -> T): T
    suspend fun <T> withScheduledTurnGate(block: suspend () -> T): T
    suspend fun awaitState(predicate: (ProjectSessionState) -> Boolean): ProjectSessionState
    suspend fun ensureLoadedLocked(origin: ConversationOrigin? = null, scheduledId: Long? = null): Result<SessionWorkerHandle, String>
    suspend fun closeLoadedLocked(): Result<Unit, String>
    suspend fun submitToWorker(worker: SessionWorkerHandle, prompt: ChatPrompt): Result<Unit, String>
    suspend fun runOnIoNonCancellable(block: suspend () -> Unit)
}

class ProjectSessionCommands(private val host: SessionCommandHost) {
    suspend fun open(): Result<Unit, String> = host.withAdmission {
        host.withGate { openLocked() }
    }

    private suspend fun openLocked(): Result<Unit, String> {
        val loaded = host.ensureLoadedLocked()
        if (loaded is Result.Failure) return loaded
        host.touch()
        return Result.Success(Unit)
    }

    suspend fun send(prompt: ChatPrompt): Result<Unit, String> = host.withAdmission { sendAdmitted(prompt) }

    private suspend fun sendAdmitted(prompt: ChatPrompt): Result<Unit, String> {
        if (isBlankPrompt(prompt)) return Result.Failure("Enter a message or attach an image.")
        return host.withGate { sendLocked(prompt) }
    }

    private suspend fun sendLocked(prompt: ChatPrompt): Result<Unit, String> {
        val ready = requireCanQueuePrompt()
        if (ready is Result.Failure) return ready
        return loadAndSendLocked(prompt)
    }

    private suspend fun loadAndSendLocked(prompt: ChatPrompt): Result<Unit, String> =
        when (val loaded = host.ensureLoadedLocked()) {
            is Result.Failure -> loaded
            is Result.Success -> sendToLoadedWorker(loaded.value, prompt)
        }

    private fun requireCanQueuePrompt(): Result<Unit, String> {
        val avail = host.available()
        if (avail is Result.Failure) return avail
        return if (hasQueuedPromptBlocker(host.currentDetails())) Result.Failure("The conversation has queued work.") else Result.Success(Unit)
    }

    private suspend fun sendToLoadedWorker(worker: SessionWorkerHandle, prompt: ChatPrompt): Result<Unit, String> {
        if (host.currentDetails().workerPhase == SessionWorkerPhase.Starting) {
            queueStartingPrompt(prompt)
            return Result.Success(Unit)
        }
        return host.submitToWorker(worker, prompt)
    }

    private fun queueStartingPrompt(prompt: ChatPrompt) {
        val queued = QueuedSessionPrompt("pending:${UUID.randomUUID()}", prompt.copy(images = prompt.images.toList()))
        host.updateDetails { it.copy(queuedPrompt = queued, chat = it.chat.withData(it.chat.data.copy(error = null))) }
        host.touch()
    }

    suspend fun steer(prompt: ChatPrompt): Result<Unit, String> = host.withAdmission {
        host.withGate { steerLocked(prompt) }
    }

    private suspend fun steerLocked(prompt: ChatPrompt): Result<Unit, String> {
        val avail = host.available()
        if (avail is Result.Failure) return avail
        val worker = host.currentActiveWorker() ?: return Result.Failure("The conversation is not running.")
        return worker.withGate { steerWorkerLocked(worker, prompt) }
    }

    private suspend fun steerWorkerLocked(worker: SessionWorkerHandle, prompt: ChatPrompt): Result<Unit, String> {
        val ready = validateSteerState(host.currentDetails(), prompt)
        if (ready is Result.Failure) return ready
        return sendSteerToGateway(worker, ChatPrompt(prompt.text, prompt.images.toList()))
    }

    private suspend fun sendSteerToGateway(worker: SessionWorkerHandle, submitted: ChatPrompt): Result<Unit, String> =
        when (val sent = worker.steer(submitted)) {
            is Result.Failure -> {
                host.emitRejected(submitted)
                host.failWorker(worker, sent.error)
                sent
            }
            is Result.Success -> commitSteerSubmission(submitted)
        }

    private fun commitSteerSubmission(submitted: ChatPrompt): Result<Unit, String> {
        host.updateDetails { current -> applySteeringState(current, submitted) }
        if (isWorkerTerminal(host.currentDetails().workerPhase)) return Result.Failure("The conversation closed while steering.")
        host.touch()
        return Result.Success(Unit)
    }

    suspend fun stop(): Result<Unit, String> = host.withAdmission { stopAdmitted() }

    private suspend fun stopAdmitted(): Result<Unit, String> =
        when (val worker = host.withGate { resolveStopWorkerLocked() }) {
            is Result.Failure -> worker
            is Result.Success -> executeControl(worker.value, SessionControlKind.Stop)
        }

    private fun resolveStopWorkerLocked(): Result<SessionWorkerHandle, String> {
        val avail = host.available()
        if (avail is Result.Failure) return avail
        val worker = host.currentActiveWorker() ?: return Result.Failure("The conversation is not running.")
        return Result.Success(worker)
    }

    suspend fun clear(): Result<Unit, String> = host.withAdmission { clearAdmitted() }

    private suspend fun clearAdmitted(): Result<Unit, String> {
        val loaded = host.withGate { prepareClearWorkerLocked() }
        if (loaded is Result.Failure) return loaded
        return awaitAndExecuteClear((loaded as Result.Success).value)
    }

    private suspend fun prepareClearWorkerLocked(): Result<SessionWorkerHandle, String> {
        val ready = validateCanClearLocked()
        if (ready is Result.Failure) return ready
        return host.ensureLoadedLocked()
    }

    private suspend fun awaitAndExecuteClear(worker: SessionWorkerHandle): Result<Unit, String> {
        host.awaitState { isWorkerPastStarting(worker) }
        val ready = host.withGate { validateCanClearLocked() }
        if (ready is Result.Failure) return ready
        return executeControl(worker, SessionControlKind.Clear)
    }

    private fun validateCanClearLocked(): Result<Unit, String> {
        val avail = host.available()
        if (avail is Result.Failure) return avail
        return checkNoQueuedWorkForClear(host.currentDetails())
    }

    suspend fun executeControl(worker: SessionWorkerHandle, kind: SessionControlKind): Result<Unit, String> =
        when (val started = startControl(worker, kind)) {
            is Result.Failure -> started
            is Result.Success -> awaitControlCompletion(worker, started.value)
        }

    private suspend fun startControl(worker: SessionWorkerHandle, kind: SessionControlKind): Result<Long, String> =
        host.withGate { startControlLocked(worker, kind) }

    private suspend fun startControlLocked(worker: SessionWorkerHandle, kind: SessionControlKind): Result<Long, String> {
        val ready = validateControlWorker(worker)
        if (ready is Result.Failure) return ready
        return worker.withGate { startControlOnWorkerLocked(worker, kind) }
    }

    private fun validateControlWorker(worker: SessionWorkerHandle): Result<Unit, String> {
        val avail = host.available()
        if (avail is Result.Failure) return avail
        if (host.isWorkerChangedOrTerminal(worker, host.currentDetails().workerPhase)) return Result.Failure("The conversation changed.")
        return Result.Success(Unit)
    }

    private suspend fun startControlOnWorkerLocked(worker: SessionWorkerHandle, kind: SessionControlKind): Result<Long, String> {
        val valid = validateControlOnWorker(worker, host.currentDetails(), kind)
        if (valid is Result.Failure) return valid
        return dispatchControlCommand(worker, kind)
    }

    private fun validateControlOnWorker(
        worker: SessionWorkerHandle,
        current: ProjectSessionDetails,
        kind: SessionControlKind,
    ): Result<Unit, String> {
        if (host.isWorkerChangedOrTerminal(worker, current.workerPhase)) return Result.Failure("The conversation changed.")
        if (current.pendingControlId != null) return Result.Failure("The chat control is in progress.")
        if (!isControlAllowed(current, kind)) return Result.Failure("The chat control is unavailable.")
        return Result.Success(Unit)
    }

    private suspend fun dispatchControlCommand(worker: SessionWorkerHandle, kind: SessionControlKind): Result<Long, String> {
        val sent = sendControlCommand(worker, kind)
        if (sent is Result.Failure) {
            host.failWorker(worker, sent.error)
            return sent
        }
        return recordPendingControl(kind)
    }

    private suspend fun sendControlCommand(worker: SessionWorkerHandle, kind: SessionControlKind): Result<Unit, String> =
        if (kind == SessionControlKind.Stop) worker.stop() else worker.clear()

    private fun recordPendingControl(kind: SessionControlKind): Result<Long, String> {
        val id = UUID.randomUUID().mostSignificantBits
        host.updateDetails { current -> applyPendingControl(current, id, kind) }
        return if (isWorkerTerminal(host.currentDetails().workerPhase)) Result.Failure("The conversation is closed.")
        else Result.Success(id)
    }

    private suspend fun awaitControlCompletion(worker: SessionWorkerHandle, controlId: Long): Result<Unit, String> {
        host.awaitState { isControlSettled(worker, controlId) }
        return resolveControlOutcome(worker, controlId)
    }

    private fun isControlSettled(worker: SessionWorkerHandle, controlId: Long): Boolean {
        val current = host.currentDetails()
        return host.isWorkerChangedOrTerminal(worker, current.workerPhase) || current.pendingControlId != controlId
    }

    private fun resolveControlOutcome(worker: SessionWorkerHandle, controlId: Long): Result<Unit, String> {
        val current = host.currentDetails()
        if (host.isWorkerChangedOrTerminal(worker, current.workerPhase)) {
            return Result.Failure(controlClosedMessage(current.chat.data.error))
        }
        val avail = host.available()
        if (avail is Result.Failure) return avail
        return finishControlOutcome(current.lastControl, controlId)
    }

    private fun controlClosedMessage(error: UiText?): String =
        if (error is UiText.Literal) error.value else "The conversation is closed."

    private fun finishControlOutcome(lastControl: SessionControlResult?, controlId: Long): Result<Unit, String> {
        val response = if (lastControl != null && lastControl.id == controlId) lastControl.result
        else Result.Failure("The chat control is unavailable.")
        if (response is Result.Success) host.touch()
        return response
    }

    suspend fun loadOlder(): Result<Unit, String> = host.withAdmission { loadOlderAdmitted() }

    private suspend fun loadOlderAdmitted(): Result<Unit, String> {
        var reserved = false
        return try {
            loadOlderReserved { reserved = true }
        } finally {
            if (reserved) releaseHistoryRequest()
        }
    }

    private suspend fun loadOlderReserved(onReserved: () -> Unit): Result<Unit, String> =
        when (val loaded = host.withGate { reserveAndLoadForHistoryLocked(onReserved) }) {
            is Result.Failure -> loaded
            is Result.Success -> awaitAndLoadHistory(loaded.value)
        }

    private suspend fun reserveAndLoadForHistoryLocked(onReserved: () -> Unit): Result<SessionWorkerHandle, String> {
        val ready = reserveHistoryRequestLocked()
        if (ready is Result.Failure) return ready
        onReserved()
        return host.ensureLoadedLocked()
    }

    private fun reserveHistoryRequestLocked(): Result<Unit, String> {
        val valid = validateHistoryReservation()
        if (valid is Result.Failure) return valid
        host.updateDetails { it.copy(historyRequests = it.historyRequests + 1) }
        return Result.Success(Unit)
    }

    private fun validateHistoryReservation(): Result<Unit, String> {
        val avail = host.available()
        if (avail is Result.Failure) return avail
        val cur = host.currentDetails()
        if (cur.pendingControlId != null) return Result.Failure("The chat control is in progress.")
        if (cur.activeScheduledId != null) return Result.Failure("A scheduled turn is running.")
        return Result.Success(Unit)
    }

    private suspend fun releaseHistoryRequest() {
        withContext(NonCancellable) {
            host.updateDetails { it.copy(historyRequests = (it.historyRequests - 1).coerceAtLeast(0)) }
        }
    }

    private suspend fun awaitAndLoadHistory(worker: SessionWorkerHandle): Result<Unit, String> {
        host.awaitState { isWorkerPastStarting(worker) }
        return host.withGate { loadHistoryLocked(worker) }
    }

    private fun isWorkerPastStarting(worker: SessionWorkerHandle): Boolean {
        val phase = host.currentDetails().workerPhase
        return host.isWorkerChangedOrTerminal(worker, phase) || phase != SessionWorkerPhase.Starting
    }

    private suspend fun loadHistoryLocked(worker: SessionWorkerHandle): Result<Unit, String> {
        val valid = validateHistoryWorker(worker)
        if (valid is Result.Failure) return valid
        return worker.withGate { loadHistoryOnWorkerLocked(worker) }
    }

    private fun validateHistoryWorker(worker: SessionWorkerHandle): Result<Unit, String> {
        val avail = host.available()
        if (avail is Result.Failure) return avail
        if (!host.isCurrentWorker(worker) || host.currentDetails().activeScheduledId != null) {
            return Result.Failure("The conversation changed.")
        }
        return Result.Success(Unit)
    }

    private suspend fun loadHistoryOnWorkerLocked(worker: SessionWorkerHandle): Result<Unit, String> {
        val current = host.currentDetails()
        if (!canLoadHistoryNow(worker, current)) return Result.Failure("History is unavailable now.")
        val cursor = availableHistoryCursor(current.chat.data) ?: return Result.Success(Unit)
        return requestHistoryPage(worker, cursor)
    }

    private fun canLoadHistoryNow(worker: SessionWorkerHandle, current: ProjectSessionDetails): Boolean =
        host.isCurrentWorker(worker) && current.workerPhase == SessionWorkerPhase.Active && isHistoryChatReady(current)

    private suspend fun requestHistoryPage(worker: SessionWorkerHandle, cursor: String): Result<Unit, String> =
        when (val loaded = worker.loadHistory(cursor)) {
            is Result.Failure -> {
                host.updateDetails { current -> setHistoryError(current, loaded.error) }
                loaded
            }
            is Result.Success -> {
                host.updateDetails { current -> markHistoryLoading(current) }
                host.touch()
                Result.Success(Unit)
            }
        }
}
