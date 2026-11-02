package com.zoffl.mybot.settings

import io.mockk.*
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.stateful.settings.AuthenticationInteraction
import com.zoffl.mybot.stateful.settings.receive

class TestAuthentication {
    val state = MutableStateFlow(ProviderAuthState())
    private val answers = Channel<Pair<String, String>>(Channel.UNLIMITED)
    val interaction = mockk<AuthenticationInteraction> {
        every { onStateChanged(any()) } answers { state.value = firstArg() }
        coEvery { requestAnswer(any()) } coAnswers {
            val prompt = firstArg<AuthPrompt>()
            var answer: String? = null
            while (answer == null) {
                val (id, value) = answers.receive()
                if (id == prompt.id) answer = value
            }
            answer
        }
    }
    fun respond(promptId: String, value: String): Result<Unit, String> {
        if (state.value.prompt?.id == promptId && state.value.submission == null) answers.trySend(promptId to value)
        return Result.Success(Unit)
    }
}
