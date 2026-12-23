package com.zoffl.mybot.ui.main

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.permissions.AppPermission
import com.zoffl.mybot.stateful.permissions.PermissionGrantWorkflow
import com.zoffl.mybot.stateful.permissions.PermissionGrantWorkflowState
import com.zoffl.mybot.stateful.permissions.PermissionLaunchDecision
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.readiness.SetupPartial
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupStatus
import com.zoffl.mybot.stateful.readiness.hasIncompleteSetup
import com.zoffl.mybot.stateful.readiness.isIncompleteReadiness
import com.zoffl.mybot.stateful.readiness.providerSetupErrorOf
import com.zoffl.mybot.stateful.readiness.searchErrorOf
import com.zoffl.mybot.stateful.readiness.shouldShowModelSetup
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine

enum class SetupCardKind {
    Model,
    DeviceControl,
    ScreenCredential,
    Search,
}

enum class PermissionGrantUiState {
    Idle,
    InProgress,
}

sealed interface MainUiState {
    data class Setup(
        val permissionGrant: PermissionGrantUiState?,
        val errors: List<UiText>,
        val cards: List<SetupCardKind>,
    ) : MainUiState

    data class Ready(
        val projects: List<Project>,
    ) : MainUiState
}

private fun setupErrors(partial: SetupPartial): List<UiText> = buildList {
    providerSetupErrorOf(partial)?.let(::add)
    searchErrorOf(partial)?.let(UiText::Literal)?.let(::add)
}

private fun setupCards(partial: SetupPartial): List<SetupCardKind> = buildList {
    if (shouldShowModelSetup(partial)) add(SetupCardKind.Model)
    if (isIncompleteReadiness(partial.device)) add(SetupCardKind.DeviceControl)
    if (isIncompleteReadiness(partial.credential)) add(SetupCardKind.ScreenCredential)
    if (isIncompleteReadiness(partial.search)) add(SetupCardKind.Search)
}

private fun permissionGrantUiState(
    partial: SetupPartial,
    workflow: PermissionGrantWorkflowState,
): PermissionGrantUiState? {
    if (partial.permissions.missing.isEmpty()) return null
    return if (workflow is PermissionGrantWorkflowState.Idle) PermissionGrantUiState.Idle else PermissionGrantUiState.InProgress
}

private fun setupUiState(
    partial: SetupPartial,
    workflow: PermissionGrantWorkflowState,
): MainUiState.Setup = MainUiState.Setup(
    permissionGrant = permissionGrantUiState(partial, workflow),
    errors = setupErrors(partial),
    cards = setupCards(partial),
)

private fun mainState(
    projects: ProjectChatsState,
    setup: SetupStatus,
    workflow: PermissionGrantWorkflowState,
): MainUiState {
    if (!setup.hasIncompleteSetup()) {
        return MainUiState.Ready(projects = projects.projects.projects)
    }
    return setupUiState(setup as SetupPartial, workflow)
}

class MainViewModel(
    projects: ProjectChats,
    readiness: SetupReadiness,
    private val permissionGrant: PermissionGrantWorkflow,
) : ViewModel() {
    private val stateful: Stateful<MainUiState> = stateful(
        scope = viewModelScope,
        initial = mainState(projects.state.value, readiness.state.value, permissionGrant.state.value),
        reduce = { it },
        combined = combine(projects.state, readiness.state, permissionGrant.state, ::mainState),
    )
    val state: StateFlow<MainUiState> = stateful.state

    suspend fun startPermissionGrant(rationalePermissions: Set<AppPermission>): PermissionLaunchDecision? =
        permissionGrant.start(rationalePermissions)

    suspend fun continuePermissionGrant(rationalePermissions: Set<AppPermission>): PermissionLaunchDecision? =
        permissionGrant.continueAfterResult(rationalePermissions)

    fun cancelPermissionGrant() {
        permissionGrant.cancel()
    }
}
