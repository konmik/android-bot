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
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.readiness.SetupPartial
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.stateful.readiness.SetupStatus
import com.zoffl.mybot.stateful.settings.configuredDefaultModel
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

sealed interface MainUiState {
    data class Setup(
        val permissions: AppPermissionState,
        val loading: Boolean,
        val showModelSetup: Boolean,
        val modelSetupError: UiText?,
        val searchSetupError: String?,
        val showDeviceControlSetup: Boolean,
        val showScreenCredentialSetup: Boolean,
        val showSearchSetup: Boolean,
    ) : MainUiState

    data class Ready(
        val permissions: AppPermissionState,
        val loading: Boolean,
        val projects: List<Project>,
    ) : MainUiState
}

val MainUiState.permissions: AppPermissionState
    get() = when (this) {
        is MainUiState.Setup -> permissions
        is MainUiState.Ready -> permissions
    }

val MainUiState.loading: Boolean
    get() = when (this) {
        is MainUiState.Setup -> loading
        is MainUiState.Ready -> loading
    }

sealed interface PermissionLaunchDecision {
    data class Runtime(val permission: AppPermission, val name: String) : PermissionLaunchDecision
    data class Settings(val permission: AppPermission, val action: String) : PermissionLaunchDecision
    data class AppDetails(val permission: AppPermission) : PermissionLaunchDecision
}

private fun providerSetupOf(partial: SetupPartial) =
    (partial.provider as? Readiness.Partial)?.state

private fun isIncompleteReadiness(readiness: Readiness<*, *>): Boolean =
    readiness is Readiness.Partial || readiness == Readiness.NotSetUp

private fun isAnyReadinessLoading(partial: SetupPartial): Boolean =
    listOf(partial.provider, partial.device, partial.credential, partial.search).any { it == Readiness.Loading }

private fun isCheckingConfiguredModel(partial: SetupPartial): Boolean {
    val catalog = providerSetupOf(partial)?.catalog ?: return false
    return catalog.refreshing && catalog.configuredDefaultModel() != null
}

private fun isSetupLoading(partial: SetupPartial, checkingModel: Boolean): Boolean {
    if (partial.permissions.missing.isNotEmpty()) return false
    return checkingModel || isAnyReadinessLoading(partial)
}

private fun shouldShowModelSetup(partial: SetupPartial, checkingModel: Boolean): Boolean =
    !checkingModel && (providerSetupOf(partial) != null || partial.provider == Readiness.NotSetUp)

private fun searchErrorOf(partial: SetupPartial): String? =
    (partial.search as? Readiness.Partial)?.state?.error

private fun setupUiState(partial: SetupPartial): MainUiState.Setup {
    val checkingModel = isCheckingConfiguredModel(partial)
    return MainUiState.Setup(
        permissions = partial.permissions,
        loading = isSetupLoading(partial, checkingModel),
        showModelSetup = shouldShowModelSetup(partial, checkingModel),
        modelSetupError = providerSetupOf(partial)?.error,
        searchSetupError = searchErrorOf(partial),
        showDeviceControlSetup = isIncompleteReadiness(partial.device),
        showScreenCredentialSetup = isIncompleteReadiness(partial.credential),
        showSearchSetup = isIncompleteReadiness(partial.search),
    )
}

private fun mainState(projects: ProjectChatsState, setup: SetupStatus): MainUiState {
    if (setup is SetupReady) {
        return MainUiState.Ready(AppPermissionState(), loading = false, projects = projects.projects.projects)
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
