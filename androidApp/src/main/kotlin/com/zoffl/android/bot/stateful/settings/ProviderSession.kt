package com.zoffl.android.bot.stateful.settings

import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderAuthUpdate
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.util.UiText

typealias ProviderState = Readiness<ProviderSessionState, ProviderSetupState>

data class ProviderAuthEvent(val sessionToken: String, val update: ProviderAuthUpdate)

sealed interface ProviderCoordinatorCatalog {
    data class Unloaded(val error: String? = null) : ProviderCoordinatorCatalog
    data class Loaded(val catalog: ProviderCatalog) : ProviderCoordinatorCatalog
}

sealed interface ProviderCoordinatorState {
    data class Active(
        val connected: Boolean = false,
        val working: Boolean = false,
        val content: ProviderCoordinatorCatalog = ProviderCoordinatorCatalog.Unloaded(),
    ) : ProviderCoordinatorState

    data object Closed : ProviderCoordinatorState
}

fun ProviderCoordinatorCatalog.catalogOrNull(): ProviderCatalog? =
    (this as? ProviderCoordinatorCatalog.Loaded)?.catalog

data class ProviderSessionState(
    val catalog: ProviderCatalog,
    val defaultModel: AvailableModel,
    val working: Boolean = false,
)

sealed interface ProviderSetupState {
    data class NeedsDefault(
        val catalog: ProviderCatalog,
        val working: Boolean = false,
    ) : ProviderSetupState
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

fun ProviderState.isCatalogRefreshing(): Boolean =
    catalog()?.refreshing == true

fun ProviderCatalog.configuredDefaultModel(): ModelRef? = defaultModel?.takeIf { model ->
    providers.any { it.id == model.provider && it.configured }
}

fun ProviderCatalog.availableDefaultModel(): AvailableModel? {
    val model = configuredDefaultModel() ?: return null
    return displayModels.firstOrNull { modelRefOf(it) == model }
}
