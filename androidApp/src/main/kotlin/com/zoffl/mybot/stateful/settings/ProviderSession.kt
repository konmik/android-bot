package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderCatalog

typealias ProviderState = Readiness<ProviderSessionState, ProviderSetupState>

data class ProviderSessionState(val catalog: ProviderCatalog, val defaultModel: AvailableModel, val working: Boolean = false)

data class ProviderSetupState(val catalog: ProviderCatalog? = null, val error: String? = null, val working: Boolean = false)

fun ProviderCatalog.configuredDefaultModel(): ModelRef? = defaultModel?.takeIf { model ->
    providers.any { it.id == model.provider && it.configured }
}

fun ProviderCatalog.availableDefaultModel(): AvailableModel? {
    val model = configuredDefaultModel() ?: return null
    return displayModels.firstOrNull { it.ref == model }
}

class AuthenticationInteraction(
    private val onStateChanged: (ProviderAuthState) -> Unit,
    private val requestAnswer: suspend (AuthPrompt) -> String,
) {
    fun onStateChanged(state: ProviderAuthState) = onStateChanged.invoke(state)
    suspend fun requestAnswer(prompt: AuthPrompt) = requestAnswer.invoke(prompt)
}
