package com.zoffl.mybot

import com.zoffl.mybot.settings.AvailableModel
import com.zoffl.mybot.settings.ModelProvider
import com.zoffl.mybot.settings.ProviderCatalog

internal fun authenticatedModelCatalog(): ProviderCatalog {
    val model = AvailableModel("test-provider", "test-model", "Test model")
    return ProviderCatalog(
        providers = listOf(ModelProvider("test-provider", "Test provider", true, emptyList(), "API key: stored")),
        models = listOf(model),
        defaultModel = model.ref,
    )
}

internal fun storedScreenCredential() = com.zoffl.mybot.settings.CredentialStatus.Stored(com.zoffl.mybot.settings.CredentialKind.Pin)
