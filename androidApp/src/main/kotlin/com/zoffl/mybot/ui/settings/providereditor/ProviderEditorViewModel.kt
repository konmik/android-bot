package com.zoffl.mybot.ui.settings.providereditor

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderMethod
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class ProviderEditorPhase { Loading, Editing, Saving, Authenticate, Completed }

data class ProviderEditorUiState(
    val provider: ModelProvider? = null, val method: ProviderMethod? = null,
    val useAsDefault: Boolean = false, val firstProvider: Boolean = false, val currentDefault: Boolean = false,
    val phase: ProviderEditorPhase = ProviderEditorPhase.Loading, val error: String? = null,
    val discard: Boolean = false, val hasChanges: Boolean = false,
) {
    val busy: Boolean get() = phase != ProviderEditorPhase.Editing
    val saving: Boolean get() = phase == ProviderEditorPhase.Saving
    val selectable: Boolean get() = !busy && !firstProvider && !currentDefault
}

private data class ProviderEditorEditState(
    val selected: Boolean = false, val phase: ProviderEditorPhase = ProviderEditorPhase.Loading,
    val error: String? = null, val discard: Boolean = false,
)

class ProviderEditorViewModel(private val session: ProviderModelsClient, private val savedState: SavedStateHandle) : ViewModel() {
    private val providerId = savedState.get<String>("provider")!!
    private val methodId = savedState.get<String>("method")!!
    private val local = MutableStateFlow(ProviderEditorEditState(selected = savedState.get<Boolean>("use-as-default") == true))
    val state = combine(session.state, local, ::project)
        .stateIn(viewModelScope, SharingStarted.Eagerly, project(session.state.value, local.value))

    private fun project(source: ProviderState, edit: ProviderEditorEditState): ProviderEditorUiState {
        val catalog = when (source) {
            is Readiness.Ready -> source.state.catalog
            is Readiness.Partial -> source.state.catalog
            Readiness.Loading, Readiness.NotSetUp -> null
        }
        val provider = catalog?.providers?.firstOrNull { it.id == providerId }
        val first = catalog?.providers?.none { it.configured } == true
        val currentDefault = catalog?.authenticatedDefaultModel?.provider == providerId
        val required = first || currentDefault
        return ProviderEditorUiState(provider, provider?.methods?.firstOrNull { it.id == methodId },
            required || edit.selected, first, currentDefault, edit.phase, edit.error, edit.discard,
            hasChanges = !required && edit.selected)
    }

    private fun current() = project(session.state.value, local.value)

    init { reload() }

    fun reload() {
        if (current().saving) return
        local.value = local.value.copy(phase = ProviderEditorPhase.Loading, error = null)
        viewModelScope.launch {
            session.load().handleFailure {
                local.value = local.value.copy(phase = ProviderEditorPhase.Editing, error = it)
                return@launch
            }
            val loaded = current()
            local.value = local.value.copy(phase = ProviderEditorPhase.Editing,
                error = if (loaded.provider == null || loaded.method == null) "This provider setup is no longer available." else null)
        }
    }

    fun selectDefault(value: Boolean) {
        if (!current().selectable) return
        savedState["use-as-default"] = value
        local.value = local.value.copy(selected = value, error = null)
    }

    fun save() {
        val current = current()
        val method = current.method ?: return
        if (current.busy || current.provider == null || !method.interactive && !current.provider.configured) return
        if (method.interactive) {
            local.value = local.value.copy(phase = ProviderEditorPhase.Authenticate)
            return
        }
        local.value = local.value.copy(phase = ProviderEditorPhase.Saving, error = null)
        viewModelScope.launch {
            if (current.useAsDefault) session.selectProviderDefault(providerId).handleFailure {
                local.value = local.value.copy(phase = ProviderEditorPhase.Editing, error = it)
                return@launch
            }
            local.value = local.value.copy(phase = ProviderEditorPhase.Completed)
        }
    }

    fun requestBack(onBack: () -> Unit) {
        if (current().saving) return
        if (current().hasChanges) local.value = local.value.copy(discard = true) else onBack()
    }

    fun dismissDiscard() { local.value = local.value.copy(discard = false) }
}
