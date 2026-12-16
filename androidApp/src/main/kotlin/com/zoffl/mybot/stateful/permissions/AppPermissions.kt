package com.zoffl.mybot.stateful.permissions

import android.util.Log
import com.zoffl.mybot.gateway.permissions.AndroidPermissions
import com.zoffl.mybot.gateway.permissions.AppPermission
import com.zoffl.mybot.gateway.permissions.AppPermissionState
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

class AppPermissions(
    private val gateway: AndroidPermissions,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val stateful: Stateful<AppPermissionState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = AppPermissionState(missing = emptyList()),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<AppPermissionState> = stateful.state

    fun initialize() {
        val token = UUID.randomUUID().toString()
        stateful.update {
            if (observerToken != null) this else copy(observerToken = token)
        }
        if (state.value.observerToken != token) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            launch { refresh() }
            gateway.changes().collect { refresh() }
        }
    }

    suspend fun refresh() {
        val stamp = UUID.randomUUID().toString()
        stateful.update { copy(revision = stamp) }
        val snapshot = gateway.read().getOrElse {
            Log.w("AppPermissions", it)
            return
        }
        stateful.update {
            if (revision == stamp) {
                copy(
                    missing = snapshot.missing,
                    requested = snapshot.requested + requested,
                    runtimeGranted = snapshot.runtimeGranted,
                )
            } else {
                this
            }
        }
    }

    suspend fun requested(permission: AppPermission) {
        val stamp = UUID.randomUUID().toString()
        stateful.update { copy(requested = requested + permission, revision = stamp) }
        gateway.markRequested(permission).handleFailure { Log.w("AppPermissions", it) }
    }
}
