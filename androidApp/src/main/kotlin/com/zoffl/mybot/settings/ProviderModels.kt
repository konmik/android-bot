package com.zoffl.mybot.settings

import kotlinx.serialization.Serializable
import kotlinx.serialization.Required

@Serializable
data class ModelRef(val provider: String, val modelId: String)

@Serializable
data class AvailableModel(val provider: String, val modelId: String, val name: String) {
    val ref get() = ModelRef(provider, modelId)
}

@Serializable
data class ProviderMethod(val id: String, val name: String, val status: String, val interactive: Boolean)

@Serializable
data class ModelProvider(val id: String, val name: String, val configured: Boolean, val methods: List<ProviderMethod>, val status: String?)

@Serializable
data class ProviderQuery(val modelSearch: String = "", val providerSearch: String = "", val method: String? = null, val scope: String? = null)

@Serializable
data class ProviderContext(val sessionId: String? = null, val cwd: String = "/workspace", val model: ModelRef? = null)

@Serializable
data class ProviderCatalog(
    @Required val providers: List<ModelProvider> = emptyList(),
    @Required val models: List<AvailableModel> = emptyList(),
    @Required val defaultModel: ModelRef? = null,
    @Required val displayModels: List<AvailableModel> = models,
    @Required val providerMatches: List<String> = providers.map { it.id },
    @Required val scope: String = "all",
    @Required val hasScopes: Boolean = false,
    @Required val diagnostics: List<String> = emptyList(),
    val refreshing: Boolean = false,
    val refreshError: String? = null,
    val selectionError: String? = null,
) {
    val authenticatedDefaultModel: ModelRef?
        get() = defaultModel?.takeIf { model ->
            providers.any { it.id == model.provider && it.configured } && displayModels.any { it.ref == model }
        }
}

@Serializable
data class AuthOption(val id: String, val label: String)

@Serializable
data class AuthPrompt(val id: String, val type: String, val message: String, val placeholder: String? = null, val options: List<AuthOption> = emptyList())

enum class ProviderAuthPhase { New, Queued, Running, Finished, Closed }

data class ProviderAuthState(
    val phase: ProviderAuthPhase = ProviderAuthPhase.New,
    val requestId: String? = null,
    val submission: String? = null,
    val running: Boolean = false,
    val prompt: AuthPrompt? = null,
    val message: String? = null,
    val url: String? = null,
    val eventType: String? = null,
    val userCode: String? = null,
)
