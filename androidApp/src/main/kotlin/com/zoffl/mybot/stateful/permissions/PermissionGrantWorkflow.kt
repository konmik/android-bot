package com.zoffl.mybot.stateful.permissions

import android.util.Log
import com.zoffl.mybot.gateway.permissions.AppPermission
import com.zoffl.mybot.gateway.permissions.AppPermissionState
import com.zoffl.mybot.gateway.permissions.PermissionRequest
import com.zoffl.mybot.util.AppDispatchers
import java.util.UUID
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

sealed interface PermissionGrantWorkflowState {
    data object Idle : PermissionGrantWorkflowState
    data object InProgress : PermissionGrantWorkflowState
}

sealed interface PermissionLaunchDecision {
    data class Runtime(val permission: AppPermission, val name: String) : PermissionLaunchDecision
    data class Settings(val permission: AppPermission, val action: String) : PermissionLaunchDecision
    data class AppDetails(val permission: AppPermission) : PermissionLaunchDecision
}

private sealed interface WorkflowInternals {
    data object Idle : WorkflowInternals
    data class Launching(val token: String) : WorkflowInternals
    data class AwaitingResult(val token: String, val remaining: List<AppPermission>) : WorkflowInternals
}

private fun projectWorkflowState(internals: WorkflowInternals): PermissionGrantWorkflowState =
    if (internals is WorkflowInternals.Idle) PermissionGrantWorkflowState.Idle else PermissionGrantWorkflowState.InProgress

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

private fun reduceWorkflowInternals(
    current: WorkflowInternals,
    permissionsState: AppPermissionState,
): WorkflowInternals =
    if (permissionsState.missing.isEmpty()) WorkflowInternals.Idle else current

class PermissionGrantWorkflow(
    private val permissions: AppPermissions,
    dispatchers: AppDispatchers,
) {
    private val exceptionHandler = CoroutineExceptionHandler { _, error ->
        Log.e("PermissionGrantWorkflow", "Unexpected permission workflow observer failure.", error)
    }
    private val scope = CoroutineScope(Job() + dispatchers.mainImmediate + exceptionHandler)
    private val internals = MutableStateFlow(reduceWorkflowInternals(WorkflowInternals.Idle, permissions.state.value))
    val state: StateFlow<PermissionGrantWorkflowState> = internals
        .map(::projectWorkflowState)
        .stateIn(scope, SharingStarted.Eagerly, projectWorkflowState(internals.value))

    init {
        scope.launch {
            permissions.state.collect { permissionsState ->
                internals.update { current -> reduceWorkflowInternals(current, permissionsState) }
            }
        }
    }

    suspend fun start(rationalePermissions: Set<AppPermission>): PermissionLaunchDecision? {
        val token = UUID.randomUUID().toString()
        val updated = internals.updateAndGet { current ->
            if (current is WorkflowInternals.Idle) WorkflowInternals.Launching(token) else current
        }
        if (updated != WorkflowInternals.Launching(token)) return null
        return advance(token, null, rationalePermissions)
    }

    suspend fun continueAfterResult(rationalePermissions: Set<AppPermission>): PermissionLaunchDecision? {
        val token = UUID.randomUUID().toString()
        val previous = internals.getAndUpdate { current ->
            if (current is WorkflowInternals.AwaitingResult) WorkflowInternals.Launching(token) else current
        }
        val awaiting = previous as? WorkflowInternals.AwaitingResult ?: return null
        return advance(token, awaiting.remaining, rationalePermissions)
    }

    fun cancel() {
        internals.update { WorkflowInternals.Idle }
    }

    private fun releaseLaunchingToken(token: String) {
        internals.update { current ->
            if (current == WorkflowInternals.Launching(token)) WorkflowInternals.Idle else current
        }
    }

    private suspend fun advance(
        token: String,
        candidates: List<AppPermission>?,
        rationalePermissions: Set<AppPermission>,
    ): PermissionLaunchDecision? {
        try {
            permissions.refresh()
            val currentState = permissions.state.value
            val pool = candidates ?: currentState.missing
            val next = pool.firstOrNull { it in currentState.missing } ?: return null
            val decision = decidePermissionLaunch(next, currentState, next in rationalePermissions)
            val remaining = remainingAfter(pool, next)
            val awaiting = WorkflowInternals.AwaitingResult(token, remaining)
            val updated = internals.updateAndGet { current ->
                if (current == WorkflowInternals.Launching(token)) awaiting else current
            }
            if (updated != awaiting) return null
            permissions.requested(next)
            return decision
        } finally {
            releaseLaunchingToken(token)
        }
    }
}
