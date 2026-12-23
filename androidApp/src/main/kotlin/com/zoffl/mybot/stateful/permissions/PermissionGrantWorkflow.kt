package com.zoffl.mybot.stateful.permissions

import com.zoffl.mybot.gateway.permissions.AppPermission
import com.zoffl.mybot.gateway.permissions.AppPermissionState
import com.zoffl.mybot.gateway.permissions.PermissionRequest
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow

sealed interface PermissionGrantWorkflowState {
    data object Idle : PermissionGrantWorkflowState
    data class Launching(val token: String) : PermissionGrantWorkflowState
    data class AwaitingResult(val token: String, val remaining: List<AppPermission>) : PermissionGrantWorkflowState
}

sealed interface PermissionLaunchDecision {
    data class Runtime(val permission: AppPermission, val name: String) : PermissionLaunchDecision
    data class Settings(val permission: AppPermission, val action: String) : PermissionLaunchDecision
    data class AppDetails(val permission: AppPermission) : PermissionLaunchDecision
}

private fun shouldOpenAppDetails(
    permission: AppPermission,
    permissionsState: AppPermissionState,
    shouldShowRationale: Boolean,
): Boolean {
    if (permission in permissionsState.runtimeGranted) return true
    return !shouldShowRationale && permission in permissionsState.requested
}

private fun decidePermissionLaunch(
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

private fun remainingAfter(
    candidates: List<AppPermission>,
    current: AppPermission,
): List<AppPermission> = candidates.dropWhile { it != current }.drop(1)

private fun reduceWorkflowState(
    current: PermissionGrantWorkflowState,
    permissionsState: AppPermissionState,
): PermissionGrantWorkflowState =
    if (permissionsState.missing.isEmpty()) PermissionGrantWorkflowState.Idle else current

class PermissionGrantWorkflow(
    private val permissions: AppPermissions,
    dispatchers: AppDispatchers,
) {
    private val stateful: Stateful<PermissionGrantWorkflowState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = PermissionGrantWorkflowState.Idle,
        reduce = { permissionsState -> reduceWorkflowState(this, permissionsState) },
        combined = permissions.state,
    )
    val state: StateFlow<PermissionGrantWorkflowState> = stateful.state

    suspend fun start(rationalePermissions: Set<AppPermission>): PermissionLaunchDecision? {
        val token = UUID.randomUUID().toString()
        stateful.update {
            if (this is PermissionGrantWorkflowState.Idle) PermissionGrantWorkflowState.Launching(token) else this
        }
        if (state.value != PermissionGrantWorkflowState.Launching(token)) return null
        return advance(token, null, rationalePermissions)
    }

    suspend fun continueAfterResult(rationalePermissions: Set<AppPermission>): PermissionLaunchDecision? {
        val awaiting = state.value as? PermissionGrantWorkflowState.AwaitingResult ?: return null
        val token = UUID.randomUUID().toString()
        stateful.update {
            if (this == awaiting) PermissionGrantWorkflowState.Launching(token) else this
        }
        if (state.value != PermissionGrantWorkflowState.Launching(token)) return null
        return advance(token, awaiting.remaining, rationalePermissions)
    }

    fun cancel() {
        stateful.update { PermissionGrantWorkflowState.Idle }
    }

    private fun releaseLaunchingToken(token: String) {
        stateful.update {
            if (this == PermissionGrantWorkflowState.Launching(token)) PermissionGrantWorkflowState.Idle else this
        }
    }

    private suspend fun advance(
        token: String,
        candidates: List<AppPermission>?,
        rationalePermissions: Set<AppPermission>,
    ): PermissionLaunchDecision? {
        try {
            permissions.refresh()
            if (state.value != PermissionGrantWorkflowState.Launching(token)) return null
            val currentState = permissions.state.value
            val pool = candidates ?: currentState.missing
            val next = pool.firstOrNull { it in currentState.missing } ?: return null
            val decision = decidePermissionLaunch(next, currentState, next in rationalePermissions)
            val remaining = remainingAfter(pool, next)
            permissions.requested(next)
            val awaiting = PermissionGrantWorkflowState.AwaitingResult(token, remaining)
            stateful.update {
                if (this == PermissionGrantWorkflowState.Launching(token)) awaiting else this
            }
            return decision.takeIf { state.value == awaiting }
        } finally {
            releaseLaunchingToken(token)
        }
    }
}
