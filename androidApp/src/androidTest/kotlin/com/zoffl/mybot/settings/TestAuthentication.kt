package com.zoffl.mybot.settings

import com.zoffl.mybot.result.Result
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow

class TestAuthentication : AuthenticationInteraction {
    val state = MutableStateFlow(ProviderAuthState())
    private val answers = Channel<Pair<String, String>>(Channel.UNLIMITED)
    override fun onStateChanged(state: ProviderAuthState) { this.state.value = state }
    override suspend fun requestAnswer(prompt: AuthPrompt): String {
        while (true) {
            val (id, value) = answers.receive()
            if (id == prompt.id) return value
        }
    }
    fun respond(promptId: String, value: String): Result<Unit, String> {
        if (state.value.prompt?.id == promptId && state.value.submission == null) answers.trySend(promptId to value)
        return Result.Success(Unit)
    }
}
