package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderCatalog

typealias ProviderState = Readiness<ProviderSessionState, ProviderSetupState>

data class ProviderSessionState(val catalog: ProviderCatalog, val defaultModel: AvailableModel, val working: Boolean = false)

data class ProviderSetupState(val catalog: ProviderCatalog? = null, val error: String? = null, val working: Boolean = false)

class AuthenticationInteraction(
    private val onStateChanged: (ProviderAuthState) -> Unit,
    private val requestAnswer: suspend (AuthPrompt) -> String,
) {
    fun onStateChanged(state: ProviderAuthState) = onStateChanged.invoke(state)
    suspend fun requestAnswer(prompt: AuthPrompt) = requestAnswer.invoke(prompt)
}
