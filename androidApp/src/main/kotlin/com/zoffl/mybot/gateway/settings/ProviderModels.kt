package com.zoffl.mybot.gateway.settings

import kotlinx.serialization.Serializable
import kotlinx.serialization.Required
import kotlinx.serialization.Transient

@Serializable
data class ModelRef(val provider: String, val modelId: String)

@Serializable
data class AvailableModel(val provider: String, val modelId: String, val name: String) {
    @Transient val ref: ModelRef = ModelRef(provider, modelId)
}

@Serializable
data class ModelEffort(val model: ModelRef, val supportedLevels: List<String>, val level: String)

@Serializable
data class ProviderMethod(
    val id: String, val name: String, val status: String, val interactive: Boolean, val configured: Boolean = false,
)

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
    val modelEffort: ModelEffort? = null,
    val connectedDraftId: String? = null,
) {
    @Transient val authenticatedDefaultModel: ModelRef? = defaultModel?.takeIf { model ->
        providers.any { it.id == model.provider && it.configured } && displayModels.any { it.ref == model }
    }
}

@Serializable
data class AuthOption(val id: String, val label: String)

@Serializable
data class AuthPrompt(val id: String, val type: String, val message: String, val placeholder: String? = null, val options: List<AuthOption> = emptyList())

data class ProviderAuthState(
    val submission: String? = null,
    val running: Boolean = false,
    val error: String? = null,
    val prompt: AuthPrompt? = null,
    val message: String? = null,
    val url: String? = null,
    val eventType: String? = null,
    val userCode: String? = null,
)
