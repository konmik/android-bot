package com.zoffl.mybot.service.schedule

import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.text
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ScheduledTurnReservation
import com.zoffl.mybot.stateful.projects.SessionAvailability
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.schedule.ScheduledTask
import com.zoffl.mybot.stateful.schedule.TaskAction
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class ScheduledPromptRunner(
    private val schedules: ScheduleTasks,
    private val projects: ProjectChats,
    private val conversations: ProjectSessionRegistry,
) {
    private val gate = Mutex()
    private val turns = mutableMapOf<String, Mutex>()
    private val activeRuns = mutableSetOf<Pair<String, String>>()
    private val finishedRuns = linkedMapOf<Pair<String, String>, Result<String?, String>>()

    suspend fun execute(task: ScheduledTask, action: TaskAction.Pi): Result<Pair<String, String?>, String> {
        currentCoroutineContext().ensureActive()
        val cwd = "/" + task.cwd.split('/').filter(String::isNotEmpty).joinToString("/")
        val location = projects.forDirectory(cwd).getOrElse { return Result.Failure(it) }
        schedules.recordConversation(task, location.id).getOrElse { return Result.Failure(it) }
        conversations.activate().getOrElse { return Result.Failure(it) }
        val conversation = conversations.resolve(location).getOrElse { return Result.Failure(it) }
        currentCoroutineContext().ensureActive()
        schedules.requireActive(task).getOrElse { return Result.Failure(it) }
        val run = task.lastRun ?: return Result.Failure("The scheduled run is unavailable.")
        val output = run(conversation, run.id, action.prompt).getOrElse { return Result.Failure(it) }
        return Result.Success("completed" to output?.takeLast(16384))
    }

    suspend fun run(session: ProjectSession, runId: String, prompt: String): Result<String?, String> {
        val reservation = session.reserveScheduled().getOrElse { return Result.Failure(it) }
        val key = session.state.value.cwd to runId
        val (turnLock, shortCircuit) = gate.withLock {
            finishedRuns[key]?.let { return@withLock null to it }
            if (!activeRuns.add(key)) return@withLock null to Result.Failure("The scheduled turn is already running.")
            turns.getOrPut(key.first) { Mutex() } to null
        }
        val mutex = turnLock ?: run {
            session.finishScheduled(reservation)
            return shortCircuit ?: Result.Failure("The scheduled turn is unavailable.")
        }
        var acquired = false
        var result: Result<String?, String>? = null
        try {
            val caller = currentCoroutineContext().job
            coroutineScope {
                val unavailable = launch(start = CoroutineStart.UNDISPATCHED) {
                    session.state.first { it.availability != SessionAvailability.Open || it.unloading }
                    caller.cancel(CancellationException("The conversation is unavailable."))
                }
                try {
                    mutex.lock()
                    acquired = true
                    result = perform(session, reservation, prompt)
                } finally {
                    unavailable.cancel()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            result = Result.Failure(error.message ?: "The scheduled prompt failed.")
        } finally {
            withContext(NonCancellable) {
                val finished = session.finishScheduled(reservation)
                if (finished is Result.Failure && result is Result.Success) result = Result.Failure(finished.error)
                gate.withLock {
                    activeRuns.remove(key)
                    result?.let { finishedRuns[key] = it }
                    while (finishedRuns.size > 128) finishedRuns.remove(finishedRuns.keys.first())
                }
                if (acquired) mutex.unlock()
            }
        }
        return result ?: Result.Failure("The scheduled prompt stopped.")
    }

    private suspend fun perform(
        session: ProjectSession,
        reservation: ScheduledTurnReservation,
        prompt: String,
    ): Result<String?, String> {
        session.startScheduledTurn(reservation, prompt).getOrElse { return Result.Failure(it) }
        val completed = session.state.first { current ->
            !current.loaded || current.chat.phase == ChatPhase.Failed ||
                current.chat.phase == ChatPhase.Ready && !current.chat.agentBusy &&
                !current.chat.loadingHistory && current.chat.pendingControl == null && !current.pending
        }
        return if (!completed.loaded || completed.chat.phase == ChatPhase.Failed ||
            completed.chat.rejectedPrompt != null || completed.chat.error != null) {
            Result.Failure(completed.chat.error ?: "The scheduled prompt failed.")
        } else {
            Result.Success(completed.chat.messages.filter { it.role == ChatRole.Assistant }
                .joinToString("\n") { it.text }.takeLast(16384).takeIf { it.isNotEmpty() })
        }
    }
}
