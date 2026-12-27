package com.zoffl.android.bot

import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.stateful.settings.CredentialStatus
import com.zoffl.android.bot.gateway.settings.CredentialKind

fun authenticatedModelCatalog(): ProviderCatalog {
    val model = AvailableModel("test-provider", "test-model", "Test model")
    return ProviderCatalog(
        providers = listOf(ModelProvider("test-provider", "Test provider", true, emptyList(), "API key: stored")),
        models = listOf(model),
        defaultModel = modelRefOf(model),
    )
}

fun storedScreenCredential() = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))
