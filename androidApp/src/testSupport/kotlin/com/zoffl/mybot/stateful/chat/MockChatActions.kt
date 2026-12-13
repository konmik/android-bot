package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.RetainedChatDraft
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map
import io.mockk.coEvery
import io.mockk.mockk

fun mockChatActions(
    send: suspend (String) -> Unit,
    sendImages: (suspend (String, List<ChatImage>) -> Boolean)?,
    loadOlder: suspend () -> Unit,
    steer: suspend (ChatPrompt) -> Boolean = { false },
    control: suspend (ChatControl) -> Boolean = { false },
): ProjectSession = mockk {
    coEvery { this@mockk.sendDraft(any()) } coAnswers {
        val draft = firstArg<RetainedChatDraft>()
        completeDraft(draft) {
            val prompt = draft.prompt
            val sent = sendImages?.invoke(prompt.text, prompt.images)
                ?: run { send(prompt.text); true }
            if (sent) Result.Success(Unit) else Result.Failure("Send failed.")
        }
    }
    coEvery { this@mockk.loadOlder() } coAnswers { loadOlder(); Result.Success(Unit) }
    coEvery { this@mockk.steerDraft(any()) } coAnswers {
        val draft = firstArg<RetainedChatDraft>()
        completeDraft(draft) {
            if (steer(draft.prompt)) Result.Success(Unit) else Result.Failure("Steer failed.")
        }
    }
    coEvery { this@mockk.control(any()) } coAnswers {
        if (control(firstArg())) Result.Success(Unit) else Result.Failure("Control failed.")
    }
    coEvery { this@mockk.clearChatDraft(any()) } coAnswers {
        completeDraft(firstArg(), checkRejection = false) { this@mockk.control(ChatControl.Clear) }
    }
}

private suspend fun ProjectSession.completeDraft(
    draft: RetainedChatDraft,
    checkRejection: Boolean = true,
    action: suspend () -> Result<Unit, String>,
): Result<RetainedChatDraft, String> {
    val previous = state.value.chat.rejectedPrompt
    return action().map {
        val current = restoreDraft(draft.prompt)
        val rejected = state.value.chat.rejectedPrompt
        if (current === draft && (!checkRejection || rejected === previous || rejected != draft.prompt)) {
            checkNotNull(retainDraft(ChatPrompt("", emptyList())))
        } else current
    }
}
