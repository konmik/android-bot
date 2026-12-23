package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.UiText

typealias ProviderState = Readiness<ProviderSessionState, ProviderSetupState>

sealed interface ProviderCoordinatorState {
    data class Active(
        val connected: Boolean = false,
        val working: Boolean = false,
        val catalog: ProviderCatalog? = null,
        val loadError: String? = null,
    ) : ProviderCoordinatorState

    data object Closed : ProviderCoordinatorState
}

data class ProviderSessionState(val catalog: ProviderCatalog, val defaultModel: AvailableModel, val working: Boolean = false)

sealed interface ProviderSetupState {
    data class NeedsDefault(val catalog: ProviderCatalog, val working: Boolean = false) : ProviderSetupState
    data class Failed(val error: UiText, val working: Boolean = false) : ProviderSetupState
}

val ProviderSetupState.working: Boolean
    get() = when (this) {
        is ProviderSetupState.NeedsDefault -> working
        is ProviderSetupState.Failed -> working
    }

fun ProviderState.catalog(): ProviderCatalog? = when (this) {
    is Readiness.Ready -> state.catalog
    is Readiness.Partial -> (state as? ProviderSetupState.NeedsDefault)?.catalog
    Readiness.Loading, Readiness.NotSetUp -> null
}

fun ProviderState.setupError(): UiText? =
    ((this as? Readiness.Partial)?.state as? ProviderSetupState.Failed)?.error

fun ProviderState.canonicalCatalog(): ProviderCatalog? =
    catalog()?.copy(refreshing = false, refreshError = null, modelEffort = null, connectedDraftId = null)

fun ProviderCatalog.configuredDefaultModel(): ModelRef? = defaultModel?.takeIf { model ->
    providers.any { it.id == model.provider && it.configured }
}

fun ProviderCatalog.availableDefaultModel(): AvailableModel? {
    val model = configuredDefaultModel() ?: return null
    return displayModels.firstOrNull { modelRefOf(it) == model }
}
