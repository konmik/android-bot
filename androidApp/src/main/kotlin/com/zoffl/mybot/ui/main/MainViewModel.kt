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
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface PermissionGrant {
    data object Idle : PermissionGrant
    data class Launch(val permission: AppPermission, val remaining: List<AppPermission>) : PermissionGrant
    data class AwaitingResult(val permission: AppPermission, val remaining: List<AppPermission>) : PermissionGrant
}

data class MainUiState(val projects: ProjectsState, val setup: SetupStatus, val grant: PermissionGrant = PermissionGrant.Idle) {
    val permissions: AppPermissionState get() = (setup as? SetupPartial)?.permissions ?: AppPermissionState(emptyList())
    val loading: Boolean get() = permissions.missing.isEmpty() && setup is SetupPartial && with(setup) {
        listOf(provider, device, credential, search).any { it == Readiness.Loading }
    }
}

private fun mainState(projects: ProjectsState, setup: SetupStatus, grant: PermissionGrant): MainUiState = MainUiState(projects, setup, grant)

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

    fun refreshPermissions() = permissions.refresh()

    private fun advance(remaining: List<AppPermission>) {
        val pending = remaining.filter { it in permissions.state.value.missing }
        grant.value = pending.firstOrNull()?.let { PermissionGrant.Launch(it, pending.drop(1)) } ?: PermissionGrant.Idle
    }
}
