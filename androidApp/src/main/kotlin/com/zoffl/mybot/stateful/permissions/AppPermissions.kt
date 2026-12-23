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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AppPermissions(
    private val gateway: AndroidPermissions,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val refreshLock = Mutex()
    private val observerLock = Any()
    private var observerJob: Job? = null
    private val stateful: Stateful<AppPermissionState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = AppPermissionState(missing = emptyList()),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<AppPermissionState> = stateful.state

    fun initialize() {
        val launched = synchronized(observerLock) {
            if (observerJob?.isCompleted == false) return
            lateinit var job: Job
            job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    launch { refresh() }
                    gateway.changes().collect { refresh() }
                } finally {
                    synchronized(observerLock) {
                        if (observerJob === job) observerJob = null
                    }
                }
            }
            observerJob = job
            job
        }
        launched.start()
    }

    suspend fun refresh() {
        refreshLock.withLock {
            val snapshot = gateway.read().getOrElse {
                Log.w("AppPermissions", it)
                return
            }
            stateful.update {
                copy(
                    missing = snapshot.missing,
                    requested = snapshot.requested + requested,
                    runtimeGranted = snapshot.runtimeGranted,
                )
            }
        }
    }

    suspend fun requested(permission: AppPermission) {
        stateful.update { copy(requested = requested + permission) }
        gateway.markRequested(permission).handleFailure { Log.w("AppPermissions", it) }
    }
}
