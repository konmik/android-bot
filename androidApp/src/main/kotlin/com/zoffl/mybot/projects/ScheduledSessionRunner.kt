package com.zoffl.mybot.projects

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
    suspend fun run(cwd: String, prompt: String, dispatch: PromptDispatch): String? {
        require(prompt.isNotBlank()) { "Enter a prompt." }
        require(cwd.startsWith('/') && '\\' !in cwd && cwd.split('/').none { it == "." || it == ".." }) { "Invalid folder path." }
        val normalizedCwd = "/" + cwd.split('/').filter { it.isNotEmpty() }.joinToString("/")
        return sessions.withScheduledTurn(normalizedCwd) { turn ->
            var submitted: ConversationSession? = null
            try {
                currentCoroutineContext().ensureActive()
                val opened = turn.open()
                while (submitted == null) {
                    val ready = opened.state.first { it.phase == ChatPhase.Failed ||
                        (it.phase == ChatPhase.Ready && !it.agentBusy && !it.selectingModel && !it.loadingHistory) }
                    check(ready.phase != ChatPhase.Failed) { ready.error ?: "${BuildConfig.APP_NAME} could not start." }
                    currentCoroutineContext().ensureActive()
                    if (turn.submit(opened, prompt, dispatch)) submitted = opened
                    else delay(1.milliseconds)
                }
                val done = opened.state.first { it.phase == ChatPhase.Failed || (it.phase == ChatPhase.Ready && !it.agentBusy) }
                check(done.phase == ChatPhase.Ready && done.error == null) { done.error ?: "${BuildConfig.APP_NAME} failed." }
                done.messages.lastOrNull()?.text?.takeLast(16384)
            } finally {
                turn.finish(submitted)
            }
        }
    }
}
