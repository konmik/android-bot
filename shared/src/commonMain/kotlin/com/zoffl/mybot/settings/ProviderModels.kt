package com.zoffl.mybot.settings

import kotlinx.serialization.Serializable

@Serializable
data class ModelRef(val provider: String, val modelId: String)

@Serializable
data class AvailableModel(val provider: String, val modelId: String, val name: String) {
    val ref get() = ModelRef(provider, modelId)
}

@Serializable
data class ProviderMethod(val id: String, val name: String)

@Serializable
data class ModelProvider(val id: String, val name: String, val authenticated: Boolean, val methods: List<ProviderMethod>)

@Serializable
data class ProviderCatalog(
    val providers: List<ModelProvider> = emptyList(),
    val models: List<AvailableModel> = emptyList(),
    val defaultModel: ModelRef? = null,
)

@Serializable
data class AuthOption(val id: String, val label: String)

@Serializable
data class AuthPrompt(val id: String, val type: String, val message: String, val placeholder: String? = null, val options: List<AuthOption> = emptyList())

data class ProviderAuthState(
    val running: Boolean = false,
    val prompt: AuthPrompt? = null,
    val message: String? = null,
    val url: String? = null,
)
