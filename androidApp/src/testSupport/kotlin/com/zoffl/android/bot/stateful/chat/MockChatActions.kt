package com.zoffl.android.bot.stateful.chat

import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.stateful.projects.ProjectSession
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.mockk

fun mockChatActions(
    send: suspend (String) -> Unit,
    sendImages: (suspend (String, List<ChatImage>) -> Boolean)?,
    loadOlder: suspend () -> Unit,
    steer: suspend (ChatPrompt) -> Boolean = { false },
    stop: suspend () -> Boolean = { false },
    clear: suspend () -> Boolean = { false },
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
    coEvery { this@mockk.stop() } coAnswers {
        if (stop()) Result.Success(Unit) else Result.Failure("Stop failed.")
    }
    coEvery { this@mockk.clear() } coAnswers {
        if (clear()) Result.Success(Unit) else Result.Failure("Clear failed.")
    }
}
