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
import java.util.concurrent.atomic.AtomicLong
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
    private val revision = AtomicLong(0L)
    private val stateful: Stateful<AppPermissionState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = AppPermissionState(missing = emptyList()),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<AppPermissionState> = stateful.state
    @Volatile private var started = false

    fun initialize() {
        if (started) return
        started = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            launch { refresh() }
            gateway.changes().collect { refresh() }
        }
    }

    suspend fun refresh() {
        val stamp = revision.incrementAndGet()
        val snapshot = gateway.read().getOrElse {
            Log.w("AppPermissions", it)
            return
        }
        if (revision.get() == stamp) {
            stateful.update {
                snapshot.copy(requested = snapshot.requested + requested)
            }
        }
    }

    suspend fun requested(permission: AppPermission) {
        revision.incrementAndGet()
        stateful.update { copy(requested = requested + permission) }
        gateway.markRequested(permission).handleFailure { Log.w("AppPermissions", it) }
    }
}
