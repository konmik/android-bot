package com.zoffl.mybot.stateful.chat

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk

fun mockChatActions(
    send: suspend (String) -> Unit,
    sendImages: (suspend (String, List<ChatImage>) -> Boolean)?,
    loadOlder: suspend () -> Unit,
    steer: suspend (ChatPrompt) -> Boolean = { false },
    control: suspend (ChatControl) -> Boolean = { false },
): ChatConversation = mockk {
    coEvery { this@mockk.send(any()) } coAnswers {
        val prompt = firstArg<ChatPrompt>()
        sendImages?.invoke(prompt.text, prompt.images)
            ?: run { send(prompt.text); true }
    }
    every { acceptsImages() } returns (sendImages != null)
    coEvery { this@mockk.loadOlder() } coAnswers { loadOlder() }
    coEvery { this@mockk.steer(any()) } coAnswers { steer(firstArg()) }
    coEvery { this@mockk.control(any()) } coAnswers { control(firstArg()) }
}
