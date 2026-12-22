package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.UiText

typealias ProviderState = Readiness<ProviderSessionState, ProviderSetupState>

data class ProviderSessionState(val catalog: ProviderCatalog, val defaultModel: AvailableModel, val working: Boolean = false)

data class ProviderSetupState(val catalog: ProviderCatalog? = null, val error: UiText? = null, val working: Boolean = false)

fun ProviderState.catalog(): ProviderCatalog? = when (this) {
    is Readiness.Ready -> state.catalog
    is Readiness.Partial -> state.catalog
    Readiness.Loading, Readiness.NotSetUp -> null
}

fun ProviderState.canonicalCatalog(): ProviderCatalog? =
    catalog()?.copy(refreshing = false, refreshError = null, modelEffort = null, connectedDraftId = null)

fun ProviderCatalog.configuredDefaultModel(): ModelRef? = defaultModel?.takeIf { model ->
    providers.any { it.id == model.provider && it.configured }
}

fun ProviderCatalog.availableDefaultModel(): AvailableModel? {
    val model = configuredDefaultModel() ?: return null
    return displayModels.firstOrNull { modelRefOf(it) == model }
}
