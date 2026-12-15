package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.stateful.readiness.Readiness

typealias ProviderState = Readiness<ProviderSessionState, ProviderSetupState>

data class ProviderSessionState(val catalog: ProviderCatalog, val defaultModel: AvailableModel, val working: Boolean = false)

data class ProviderSetupState(val catalog: ProviderCatalog? = null, val error: String? = null, val working: Boolean = false)

fun ProviderCatalog.configuredDefaultModel(): ModelRef? = defaultModel?.takeIf { model ->
    providers.any { it.id == model.provider && it.configured }
}

fun ProviderCatalog.availableDefaultModel(): AvailableModel? {
    val model = configuredDefaultModel() ?: return null
    return displayModels.firstOrNull { modelRefOf(it) == model }
}
