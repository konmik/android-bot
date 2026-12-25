package com.zoffl.android.bot.stateful.projects

import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.PiSessionEvent
import com.zoffl.android.bot.util.Result

class ProjectSessionReceiver(private val host: SessionCommandHost) {
    suspend fun receive(worker: SessionWorkerHandle, event: PiSessionEvent) {
        val effect = worker.withGate { receiveLocked(worker, event) }
        applyReceiveEffect(worker, effect)
    }

    private fun isRunningCurrentWorker(worker: SessionWorkerHandle, phase: SessionWorkerPhase): Boolean =
        host.isCurrentWorker(worker) && isWorkerRunning(phase)

    private fun receiveLocked(worker: SessionWorkerHandle, event: PiSessionEvent): SessionReceiveStepEffect {
        val current = host.currentDetails()
        if (!isRunningCurrentWorker(worker, current.workerPhase)) return SessionReceiveStepEffect()
        if (event is PiSessionEvent.Fatal) {
            host.failWorker(worker, event.error)
            return SessionReceiveStepEffect()
        }
        return receiveNonFatalLocked(worker, current, event)
    }

    private fun receiveNonFatalLocked(
        worker: SessionWorkerHandle,
        current: ProjectSessionDetails,
        event: PiSessionEvent,
    ): SessionReceiveStepEffect {
        val control = controlEventInfo(event)
        if (control != null && current.pendingControlKind != control.kind) return SessionReceiveStepEffect()
        val transition = computeReceiveTransition(current, event, control)
        return commitReceiveTransition(worker, current, transition)
    }

    private fun commitReceiveTransition(
        worker: SessionWorkerHandle,
        current: ProjectSessionDetails,
        transition: SessionReceiveTransition,
    ): SessionReceiveStepEffect {
        val next = transition.next
        if (shouldFinishDeviceTurn(current, next)) {
            host.updateDetails { finishingDetails(current, next) }
            return SessionReceiveStepEffect(settledAfterFinishing = next, rejectedToEmit = transition.rejectedToEmit)
        }
        return commitImmediateTransition(worker, next, transition.rejectedToEmit)
    }

    private fun commitImmediateTransition(
        worker: SessionWorkerHandle,
        next: ProjectSessionDetails,
        rejectedToEmit: ChatPrompt?,
    ): SessionReceiveStepEffect {
        host.updateDetails { next }
        if (isWorkerTerminal(next.workerPhase)) {
            worker.closeGateway()
            return SessionReceiveStepEffect(rejectedToEmit = rejectedToEmit)
        }
        val shouldDispatch = handleReadyTransition(next)
        return SessionReceiveStepEffect(shouldDispatchQueued = shouldDispatch, rejectedToEmit = rejectedToEmit)
    }

    private fun handleReadyTransition(next: ProjectSessionDetails): Boolean {
        if (!canSubmitNow(next)) return false
        host.touch()
        return next.queuedPrompt != null && next.availability == SessionAvailability.Open
    }

    private fun emitRejectedPrompt(prompt: ChatPrompt?) {
        if (prompt != null) host.emitRejected(prompt)
    }

    private suspend fun applyReceiveEffect(worker: SessionWorkerHandle, effect: SessionReceiveStepEffect) {
        emitRejectedPrompt(effect.rejectedToEmit)
        val settled = effect.settledAfterFinishing
        if (settled != null) finishDeviceAfterTurn(worker, settled)
        if (effect.shouldDispatchQueued) host.launchOnScope { dispatchQueued(worker) }
    }

    private suspend fun finishDeviceAfterTurn(worker: SessionWorkerHandle, settled: ProjectSessionDetails) {
        when (val finished = worker.finishDevice()) {
            is Result.Failure -> host.failWorker(worker, finished.error)
            is Result.Success -> applySettledAfterFinishing(worker, settled)
        }
    }

    private fun applySettledAfterFinishing(worker: SessionWorkerHandle, settled: ProjectSessionDetails) {
        host.updateDetails { current -> mergeSettledIfCurrent(worker, current, settled) }
        host.touch()
    }

    private fun mergeSettledIfCurrent(
        worker: SessionWorkerHandle,
        current: ProjectSessionDetails,
        settled: ProjectSessionDetails,
    ): ProjectSessionDetails =
        if (!host.isCurrentWorker(worker) || isWorkerTerminal(current.workerPhase)) current
        else mergeSettledDetails(current, settled)

    private suspend fun dispatchQueued(worker: SessionWorkerHandle) {
        host.withGate { dispatchQueuedLocked(worker) }
    }

    private suspend fun dispatchQueuedLocked(worker: SessionWorkerHandle) {
        val queued = readyQueuedPrompt(worker, host.currentDetails()) ?: return
        val sent = host.submitToWorker(worker, queued.prompt)
        if (sent is Result.Failure) failQueuedDispatch(worker, queued.prompt, sent.error)
    }

    private fun readyQueuedPrompt(worker: SessionWorkerHandle, cur: ProjectSessionDetails): QueuedSessionPrompt? {
        if (!isOpenCurrentWorker(worker, cur)) return null
        return if (canSubmitNow(cur)) cur.queuedPrompt else null
    }

    private fun isOpenCurrentWorker(worker: SessionWorkerHandle, cur: ProjectSessionDetails): Boolean =
        host.isCurrentWorker(worker) && !isWorkerTerminal(cur.workerPhase) && cur.availability == SessionAvailability.Open

    private fun failQueuedDispatch(worker: SessionWorkerHandle, prompt: ChatPrompt, error: String) {
        host.updateDetails { current -> clearQueuedOnFailure(worker, current, error) }
        host.emitRejected(prompt)
    }

    private fun clearQueuedOnFailure(
        worker: SessionWorkerHandle,
        current: ProjectSessionDetails,
        error: String,
    ): ProjectSessionDetails {
        if (!host.isCurrentWorker(worker)) return current
        return clearQueuedIfNotTerminal(current, error)
    }
}
