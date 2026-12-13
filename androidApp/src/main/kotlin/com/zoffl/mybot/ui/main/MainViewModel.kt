package com.zoffl.mybot.ui.main

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.permissions.AppPermission
import com.zoffl.mybot.stateful.permissions.AppPermissionState
import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.readiness.SetupPartial
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupStatus
import com.zoffl.mybot.stateful.settings.configuredDefaultModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

data class MainUiState(
    val projects: ProjectsState,
    val setup: SetupStatus,
    val permissions: AppPermissionState,
    val loading: Boolean,
    val showModelSetup: Boolean,
    val modelSetupError: String?,
)

private fun mainState(projects: ProjectChatsState, setup: SetupStatus): MainUiState {
    val partial = setup as? SetupPartial
    val provider = partial?.provider
    val providerSetup = (provider as? Readiness.Partial)?.state
    val catalog = providerSetup?.catalog
    val checkingModel = catalog?.refreshing == true && catalog.configuredDefaultModel() != null
    val permissions = partial?.permissions ?: AppPermissionState(emptyList())
    val loading = permissions.missing.isEmpty() && partial != null && with(partial) {
        checkingModel || listOf(provider, device, credential, search).any { it == Readiness.Loading }
    }
    val showModelSetup = !checkingModel && (providerSetup != null || provider == Readiness.NotSetUp)
    return MainUiState(projects.projects, setup, permissions, loading, showModelSetup, providerSetup?.error)
}

class MainViewModel(
    projects: ProjectChats,
    readiness: SetupReadiness,
    private val permissions: AppPermissions,
) : ViewModel() {
    val state = combine(projects.state, readiness.state, ::mainState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, mainState(projects.state.value, readiness.state.value))

    fun refreshPermissions(): List<AppPermission> {
        permissions.refresh()
        return permissions.state.value.missing
    }

    fun markPermissionRequested(permission: AppPermission) {
        permissions.requested(permission)
    }
}
