package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.stateful.readiness.Readiness
import kotlinx.coroutines.flow.StateFlow
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery

typealias ProviderState = Readiness<ProviderSessionState, ProviderSetupState>

data class ProviderSessionState(val catalog: ProviderCatalog, val defaultModel: AvailableModel, val working: Boolean = false)

data class ProviderSetupState(val catalog: ProviderCatalog? = null, val error: String? = null, val working: Boolean = false)

interface ProviderSession {
    val state: StateFlow<ProviderState>
    suspend fun load(): Result<Unit, String>
    suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String>
    suspend fun refresh(): Result<Unit, String>
    suspend fun setDefault(model: ModelRef): Result<Unit, String>
    suspend fun signIn(provider: String, method: String, interaction: AuthenticationInteraction): Result<Unit, String>
}

interface AuthenticationInteraction {
    fun onStateChanged(state: ProviderAuthState)
    suspend fun requestAnswer(prompt: AuthPrompt): String
}
