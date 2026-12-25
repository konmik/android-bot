package com.zoffl.android.bot.stateful.projects

import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.stateful.chat.ConversationOrigin
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.stateful.chat.displayPolicy
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class ProjectSessionScheduledTurn(
    private val host: SessionCommandHost,
    private val commands: ProjectSessionCommands,
) {
    suspend fun run(prompt: String): Result<String?, String> = host.withScheduledTurnGate {
        val turnId = UUID.randomUUID().mostSignificantBits
        when (val admitted = admitScheduledTurn()) {
            is Result.Failure -> admitted
            is Result.Success -> runAdmittedScheduledTurn(turnId, prompt)
        }
    }

    private suspend fun admitScheduledTurn(): Result<Unit, String> = host.withAdmission {
        host.withGate { reserveScheduledTurnLocked() }
    }

    private fun reserveScheduledTurnLocked(): Result<Unit, String> {
        val ready = requireScheduledAvailable()
        if (ready is Result.Failure) return ready
        host.updateDetails { it.copy(scheduledCount = it.scheduledCount + 1) }
        return Result.Success(Unit)
    }

    private suspend fun runAdmittedScheduledTurn(turnId: Long, prompt: String): Result<String?, String> =
        try {
            executeScheduledTurn(turnId, prompt)
        } finally {
            cleanupScheduledTurn(turnId)
        }

    private suspend fun executeScheduledTurn(turnId: Long, prompt: String): Result<String?, String> =
        when (val acquired = acquireScheduledWorker(turnId)) {
            is Result.Failure -> acquired
            is Result.Success -> runScheduledTurnOnWorker(acquired.value, turnId, prompt)
        }

    private suspend fun acquireScheduledWorker(turnId: Long): Result<SessionWorkerHandle, String> =
        when (val initial = host.withGate { ensureScheduledWorkerLocked(turnId) }) {
            is Result.Failure -> initial
            is Result.Success -> waitForScheduledWorker(turnId, initial.value)
        }

    private suspend fun ensureScheduledWorkerLocked(turnId: Long): Result<SessionWorkerHandle, String> {
        val ready = requireScheduledAvailable()
        if (ready is Result.Failure) return ready
        return host.ensureLoadedLocked(ConversationOrigin.Scheduled, turnId)
    }

    private suspend fun waitForScheduledWorker(turnId: Long, worker: SessionWorkerHandle): Result<SessionWorkerHandle, String> =
        when (val step = awaitAndConfirmScheduledWorker(worker, turnId)) {
            is Result.Failure -> step
            is Result.Success -> continueScheduledWorkerWait(turnId, worker, step.value)
        }

    private suspend fun awaitAndConfirmScheduledWorker(
        worker: SessionWorkerHandle,
        turnId: Long,
    ): Result<SessionWorkerHandle?, String> {
        host.awaitState { isScheduledWorkerReady(worker) }
        return host.withGate { confirmScheduledWorkerLocked(worker, turnId) }
    }

    private suspend fun continueScheduledWorkerWait(
        turnId: Long,
        worker: SessionWorkerHandle,
        reopened: SessionWorkerHandle?,
    ): Result<SessionWorkerHandle, String> =
        if (reopened == null) Result.Success(worker) else waitForScheduledWorker(turnId, reopened)

    private fun isScheduledWorkerReady(worker: SessionWorkerHandle): Boolean {
        val current = host.currentDetails()
        return host.isWorkerChangedOrTerminal(worker, current.workerPhase) || isIdleForScheduledTurn(current)
    }

    private suspend fun confirmScheduledWorkerLocked(
        worker: SessionWorkerHandle,
        turnId: Long,
    ): Result<SessionWorkerHandle?, String> {
        val valid = validateScheduledWorkerAlive(worker)
        if (valid is Result.Failure) return valid
        if (worker.origin().displayPolicy == ConversationOrigin.Scheduled.displayPolicy) {
            currentCoroutineContext().ensureActive()
            host.updateDetails { it.copy(activeScheduledId = turnId) }
            return Result.Success(null)
        }
        return reopenScheduledWorkerLocked(turnId)
    }

    private fun validateScheduledWorkerAlive(worker: SessionWorkerHandle): Result<Unit, String> {
        val ready = requireScheduledAvailable()
        if (ready is Result.Failure) return ready
        val current = host.currentDetails()
        if (host.isWorkerChangedOrTerminal(worker, current.workerPhase)) {
            return Result.Failure(scheduledStoppedMessage(current.chat.data.error))
        }
        return Result.Success(Unit)
    }

    private fun scheduledStoppedMessage(error: UiText?): String =
        if (error is UiText.Literal) error.value else "The conversation stopped."

    private suspend fun reopenScheduledWorkerLocked(turnId: Long): Result<SessionWorkerHandle?, String> =
        when (val closed = host.closeLoadedLocked()) {
            is Result.Failure -> closed
            is Result.Success -> host.ensureLoadedLocked(ConversationOrigin.Scheduled, turnId)
        }

    private suspend fun runScheduledTurnOnWorker(
        worker: SessionWorkerHandle,
        turnId: Long,
        prompt: String,
    ): Result<String?, String> =
        when (val cleared = commands.executeControl(worker, SessionControlKind.Clear)) {
            is Result.Failure -> cleared
            is Result.Success -> submitAndAwaitScheduledTurn(worker, turnId, prompt)
        }

    private suspend fun submitAndAwaitScheduledTurn(
        worker: SessionWorkerHandle,
        turnId: Long,
        prompt: String,
    ): Result<String?, String> {
        val priorCount = host.currentDetails().chat.data.messages.size
        return when (val sent = host.withGate { submitScheduledPromptLocked(worker, turnId, prompt) }) {
            is Result.Failure -> sent
            is Result.Success -> awaitScheduledTurnResult(priorCount)
        }
    }

    private suspend fun submitScheduledPromptLocked(
        worker: SessionWorkerHandle,
        turnId: Long,
        prompt: String,
    ): Result<Unit, String> {
        val valid = validateScheduledSubmitWorker(worker, turnId)
        if (valid is Result.Failure) return valid
        currentCoroutineContext().ensureActive()
        return host.submitToWorker(worker, ChatPrompt(prompt, emptyList()))
    }

    private fun isActiveScheduledWorker(worker: SessionWorkerHandle, turnId: Long): Boolean =
        host.isCurrentWorker(worker) && host.currentDetails().activeScheduledId == turnId

    private fun validateScheduledSubmitWorker(worker: SessionWorkerHandle, turnId: Long): Result<Unit, String> {
        val ready = requireScheduledAvailable()
        if (ready is Result.Failure) return ready
        if (!isActiveScheduledWorker(worker, turnId)) return Result.Failure("The conversation changed.")
        return Result.Success(Unit)
    }

    private suspend fun awaitScheduledTurnResult(priorCount: Int): Result<String?, String> {
        val settled = host.awaitState { isScheduledTurnSettled(it) }
        return extractScheduledTurnOutput(settled, priorCount)
    }

    private suspend fun cleanupScheduledTurn(turnId: Long) {
        host.runOnIoNonCancellable {
            host.withGate { cleanupScheduledTurnLocked(turnId) }
        }
    }

    private suspend fun cleanupScheduledTurnLocked(turnId: Long) {
        if (host.currentDetails().activeScheduledId == turnId) closeScheduledWorkerOnCleanup()
        host.updateDetails { current -> decrementScheduledTurn(current, turnId) }
        host.touch()
    }

    private suspend fun closeScheduledWorkerOnCleanup() {
        val closed = host.closeLoadedLocked()
        if (closed is Result.Failure) host.publishFailure(closed.error)
    }

    private fun requireScheduledAvailable(): Result<Unit, String> {
        val avail = host.available()
        if (avail is Result.Failure) return avail
        if (host.currentDetails().unloading) return Result.Failure("The conversation is unavailable.")
        return Result.Success(Unit)
    }
}
