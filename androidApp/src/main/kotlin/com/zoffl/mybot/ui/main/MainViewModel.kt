package com.zoffl.mybot.ui.main

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.permissions.AppPermission
import com.zoffl.mybot.gateway.permissions.AppPermissionState
import com.zoffl.mybot.gateway.permissions.PermissionRequest
import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.readiness.SetupPartial
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupStatus
import com.zoffl.mybot.stateful.readiness.hasIncompleteSetup
import com.zoffl.mybot.stateful.readiness.isIncompleteReadiness
import com.zoffl.mybot.stateful.readiness.providerSetupOf
import com.zoffl.mybot.stateful.readiness.searchErrorOf
import com.zoffl.mybot.stateful.readiness.shouldShowModelSetup
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

sealed interface MainUiState {
    data class Setup(
        val permissions: AppPermissionState,
        val showModelSetup: Boolean,
        val modelSetupError: UiText?,
        val searchSetupError: String?,
        val showDeviceControlSetup: Boolean,
        val showScreenCredentialSetup: Boolean,
        val showSearchSetup: Boolean,
    ) : MainUiState

    data class Ready(
        val permissions: AppPermissionState,
        val projects: List<Project>,
    ) : MainUiState
}

val MainUiState.permissions: AppPermissionState
    get() = when (this) {
        is MainUiState.Setup -> permissions
        is MainUiState.Ready -> permissions
    }

sealed interface PermissionLaunchDecision {
    data class Runtime(val permission: AppPermission, val name: String) : PermissionLaunchDecision
    data class Settings(val permission: AppPermission, val action: String) : PermissionLaunchDecision
    data class AppDetails(val permission: AppPermission) : PermissionLaunchDecision
}

private fun setupUiState(partial: SetupPartial): MainUiState.Setup = MainUiState.Setup(
    permissions = partial.permissions,
    showModelSetup = shouldShowModelSetup(partial),
    modelSetupError = providerSetupOf(partial)?.error,
    searchSetupError = searchErrorOf(partial),
    showDeviceControlSetup = isIncompleteReadiness(partial.device),
    showScreenCredentialSetup = isIncompleteReadiness(partial.credential),
    showSearchSetup = isIncompleteReadiness(partial.search),
)

private fun mainState(projects: ProjectChatsState, setup: SetupStatus): MainUiState {
    if (!setup.hasIncompleteSetup()) {
        return MainUiState.Ready(AppPermissionState(), projects = projects.projects.projects)
    }
    return setupUiState(setup as SetupPartial)
}

private fun shouldOpenAppDetails(
    permission: AppPermission,
    permissionsState: AppPermissionState,
    shouldShowRationale: Boolean,
): Boolean {
    if (permission in permissionsState.runtimeGranted) return true
    return isPermanentlyDenied(permission, permissionsState, shouldShowRationale)
}

private fun isPermanentlyDenied(
    permission: AppPermission,
    permissionsState: AppPermissionState,
    shouldShowRationale: Boolean,
): Boolean {
    if (shouldShowRationale) return false
    return permission in permissionsState.requested
}

class MainViewModel(
    projects: ProjectChats,
    readiness: SetupReadiness,
    private val permissions: AppPermissions,
) : ViewModel() {
    private val stateful: Stateful<MainUiState> = stateful(
        scope = viewModelScope,
        initial = mainState(projects.state.value, readiness.state.value),
        reduce = { it },
        combined = combine(projects.state, readiness.state, ::mainState),
    )
    val state: StateFlow<MainUiState> = stateful.state

    suspend fun refreshPermissions() {
        permissions.refresh()
    }

    fun markPermissionRequested(permission: AppPermission) {
        viewModelScope.launch { permissions.requested(permission) }
    }

    fun decidePermissionLaunch(
        permission: AppPermission,
        permissionsState: AppPermissionState,
        shouldShowRationale: Boolean,
    ): PermissionLaunchDecision = when (val request = permission.request) {
        is PermissionRequest.Settings -> PermissionLaunchDecision.Settings(permission, request.action)
        is PermissionRequest.Runtime -> if (shouldOpenAppDetails(permission, permissionsState, shouldShowRationale)) {
            PermissionLaunchDecision.AppDetails(permission)
        } else {
            PermissionLaunchDecision.Runtime(permission, request.name)
        }
    }
}
