package com.zoffl.mybot.ui.main

import com.zoffl.mybot.stateful.permissions.AppPermission
import com.zoffl.mybot.stateful.permissions.AppPermissionState
import com.zoffl.mybot.stateful.permissions.AppPermissions
import kotlinx.coroutines.flow.MutableStateFlow
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.readiness.SetupPartial
import com.zoffl.mybot.stateful.readiness.SetupStatus
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.settings.configuredDefaultModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface PermissionGrant {
    data object Idle : PermissionGrant
    data class Launch(val permission: AppPermission, val remaining: List<AppPermission>) : PermissionGrant
    data class AwaitingResult(val permission: AppPermission, val remaining: List<AppPermission>) : PermissionGrant
}

data class MainUiState(
    val projects: ProjectsState,
    val setup: SetupStatus,
    val grant: PermissionGrant,
    val permissions: AppPermissionState,
    val loading: Boolean,
    val showModelSetup: Boolean,
    val modelSetupError: String?,
)

private fun mainState(projects: ProjectsState, setup: SetupStatus, grant: PermissionGrant): MainUiState {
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
    return MainUiState(projects, setup, grant, permissions, loading, showModelSetup, providerSetup?.error)
}

class MainViewModel(
    projects: StoredProjectRepository,
    readiness: SetupReadiness,
    settings: StoredWebSearch,
    private val permissions: AppPermissions,
) : ViewModel() {
    private val grant = MutableStateFlow<PermissionGrant>(PermissionGrant.Idle)
    val state = combine(projects.state, readiness.state, grant, ::mainState)
        .stateIn(viewModelScope, SharingStarted.Eagerly,
            mainState(projects.state.value, readiness.state.value, grant.value))

    init {
        viewModelScope.launch { settings.load().handleFailure { } }
    }

    fun grantPermissions() {
        if (grant.value != PermissionGrant.Idle) return
        permissions.refresh()
        advance(permissions.state.value.missing)
    }

    fun permissionLaunched() {
        val current = grant.value as? PermissionGrant.Launch ?: return
        grant.value = PermissionGrant.AwaitingResult(current.permission, current.remaining)
        permissions.requested(current.permission)
    }

    fun permissionFinished() {
        val current = grant.value as? PermissionGrant.AwaitingResult ?: return
        permissions.refresh()
        advance(current.remaining)
    }

    private fun advance(remaining: List<AppPermission>) {
        val pending = remaining.filter { it in permissions.state.value.missing }
        grant.value = pending.firstOrNull()?.let { PermissionGrant.Launch(it, pending.drop(1)) } ?: PermissionGrant.Idle
    }
}
