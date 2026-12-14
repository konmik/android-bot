package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.mockk

fun mockChatActions(
    send: suspend (String) -> Unit,
    sendImages: (suspend (String, List<ChatImage>) -> Boolean)?,
    loadOlder: suspend () -> Unit,
    steer: suspend (ChatPrompt) -> Boolean = { false },
    control: suspend (ChatControl) -> Boolean = { false },
): ProjectSession = mockk {
    coEvery { this@mockk.send(any()) } coAnswers {
        val prompt = firstArg<ChatPrompt>()
        val sent = sendImages?.invoke(prompt.text, prompt.images)
            ?: run { send(prompt.text); true }
        if (sent) Result.Success(Unit) else Result.Failure("Send failed.")
    }
    coEvery { this@mockk.loadOlder() } coAnswers { loadOlder(); Result.Success(Unit) }
    coEvery { this@mockk.steer(any()) } coAnswers {
        if (steer(firstArg())) Result.Success(Unit) else Result.Failure("Steer failed.")
    }
    coEvery { this@mockk.control(any()) } coAnswers {
        if (control(firstArg())) Result.Success(Unit) else Result.Failure("Control failed.")
    }
}
