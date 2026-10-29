package com.zoffl.mybot.projects

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ConversationSession
import com.zoffl.mybot.schedule.PromptDispatch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlin.time.Duration.Companion.milliseconds

class ScheduledSessionRunner(private val sessions: ProjectSessions) {
    suspend fun run(cwd: String, prompt: String, dispatch: PromptDispatch): Result<String?, String> {
        if (prompt.isBlank()) return Result.Failure("Enter a prompt.")
        if (!cwd.startsWith('/') || '\\' in cwd || cwd.split('/').any { it == "." || it == ".." }) return Result.Failure("Invalid folder path.")
        val normalizedCwd = "/" + cwd.split('/').filter { it.isNotEmpty() }.joinToString("/")
        return sessions.withScheduledTurn(normalizedCwd) { turn ->
            var submitted: ConversationSession? = null
            try {
                currentCoroutineContext().ensureActive()
                val opened = turn.open().getOrElse { return@withScheduledTurn Result.Failure(it) }
                while (submitted == null) {
                    val ready = opened.state.first { it.phase == ChatPhase.Failed ||
                        (it.phase == ChatPhase.Ready && !it.agentBusy && !it.selectingModel && !it.loadingHistory) }
                    if (ready.phase == ChatPhase.Failed) return@withScheduledTurn Result.Failure(ready.error ?: "${BuildConfig.APP_NAME} could not start.")
                    currentCoroutineContext().ensureActive()
                    if (turn.submit(opened, prompt, dispatch).getOrElse { return@withScheduledTurn Result.Failure(it) }) submitted = opened
                    else delay(1.milliseconds)
                }
                val done = opened.state.first { it.phase == ChatPhase.Failed || (it.phase == ChatPhase.Ready && !it.agentBusy) }
                if (done.phase != ChatPhase.Ready || done.error != null) return@withScheduledTurn Result.Failure(done.error ?: "${BuildConfig.APP_NAME} failed.")
                Result.Success(done.messages.lastOrNull()?.text?.takeLast(16384))
            } finally {
                turn.finish(submitted)
            }
        }
    }
}
