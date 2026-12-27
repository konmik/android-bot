package com.zoffl.android.bot.gateway.settings

import kotlinx.serialization.Required
import kotlinx.serialization.Serializable

@Serializable data class ModelRef(val provider: String, val modelId: String)

@Serializable data class AvailableModel(val provider: String, val modelId: String, val name: String)

fun modelRefOf(model: AvailableModel): ModelRef = ModelRef(model.provider, model.modelId)

@Serializable data class ModelEffort(val model: ModelRef, val supportedLevels: List<String>, val level: String)

@Serializable data class ProviderMethod(
    val id: String, val name: String, val status: String, val interactive: Boolean, val configured: Boolean = false,
)

@Serializable data class ModelProvider(val id: String, val name: String, val configured: Boolean, val methods: List<ProviderMethod>, val status: String?, val removable: Boolean = false)

@Serializable data class ProviderQuery(val modelSearch: String = "", val providerSearch: String = "", val method: String? = null, val scope: String? = null)

@Serializable data class ProviderContext(val cwd: String = "/workspace", val model: ModelRef? = null)

@Serializable data class ProviderCatalog(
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
)

data class AuthOption(val id: String, val label: String)

enum class AuthInputKind {
    Text,
    Secret,
    ManualCode,
}

sealed interface AuthPrompt {
    data class Input(
        val kind: AuthInputKind,
        val message: String,
        val placeholder: String? = null,
    ) : AuthPrompt

    data class Select(
        val message: String,
        val options: List<AuthOption>,
    ) : AuthPrompt
}

val AuthPrompt.message: String
    get() = when (this) {
        is AuthPrompt.Input -> message
        is AuthPrompt.Select -> message
    }

enum class ProviderAuthLinkMode {
    BrowserUrl,
    DeviceCode,
}

sealed interface ProviderAuthUpdate {
    data class Prompt(val promptId: String, val value: AuthPrompt) : ProviderAuthUpdate
    data class PromptClosed(val promptId: String) : ProviderAuthUpdate
    data class Progress(
        val message: String?,
        val url: String?,
        val linkMode: ProviderAuthLinkMode?,
        val userCode: String?,
    ) : ProviderAuthUpdate
}
