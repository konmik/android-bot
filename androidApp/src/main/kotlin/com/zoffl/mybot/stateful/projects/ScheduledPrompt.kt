package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.schedule.PromptDispatch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlin.time.Duration.Companion.milliseconds

suspend fun ProjectSessionRegistry.runScheduledPrompt(cwd: String, prompt: String, dispatch: PromptDispatch): Result<String?, String> {
    if (prompt.isBlank()) return Result.Failure("Enter a prompt.")
    if (!cwd.startsWith('/') || '\\' in cwd || cwd.split('/').any { it == "." || it == ".." }) return Result.Failure("Invalid folder path.")
    val normalizedCwd = "/" + cwd.split('/').filter { it.isNotEmpty() }.joinToString("/")
    return withScheduledTurn(normalizedCwd) { turn ->
        var submitted: ConversationSession? = null
        try {
            currentCoroutineContext().ensureActive()
            val opened = turn.open().getOrElse { return@withScheduledTurn Result.Failure(it) }
            while (submitted == null) {
                val ready = opened.state.first { it.phase == ChatPhase.Failed ||
                    (it.phase == ChatPhase.Ready && !it.agentBusy && !it.loadingHistory) }
                if (ready.phase == ChatPhase.Failed) return@withScheduledTurn Result.Failure(ready.error!!)
                currentCoroutineContext().ensureActive()
                if (turn.submit(opened, prompt, dispatch).getOrElse { return@withScheduledTurn Result.Failure(it) }) submitted = opened
                else delay(1.milliseconds)
            }
            val done = opened.state.first { it.phase == ChatPhase.Failed || (it.phase == ChatPhase.Ready && !it.agentBusy) }
            done.error?.let { return@withScheduledTurn Result.Failure(it) }
            Result.Success(done.messages.lastOrNull()?.text?.takeLast(16384))
        } finally {
            turn.finish(submitted)
        }
    }
}
