package com.zoffl.mybot

import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ref
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.CredentialKind

fun authenticatedModelCatalog(): ProviderCatalog {
    val model = AvailableModel("test-provider", "test-model", "Test model")
    return ProviderCatalog(
        providers = listOf(ModelProvider("test-provider", "Test provider", true, emptyList(), "API key: stored")),
        models = listOf(model),
        defaultModel = model.ref,
    )
}

fun storedScreenCredential() = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))
