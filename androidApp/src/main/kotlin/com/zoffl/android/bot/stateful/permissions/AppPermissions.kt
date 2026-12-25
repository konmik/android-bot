package com.zoffl.android.bot.stateful.permissions

import android.util.Log
import com.zoffl.android.bot.gateway.permissions.AndroidPermissions
import com.zoffl.android.bot.gateway.permissions.AppPermission
import com.zoffl.android.bot.gateway.permissions.AppPermissionState
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class AppPermissions(
    private val gateway: AndroidPermissions,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val observerLock = Any()
    private var observerJob: Job? = null
    private val mutableState = MutableStateFlow(AppPermissionState())
    val state: StateFlow<AppPermissionState> = mutableState.asStateFlow()

    fun initialize() {
        val launched = synchronized(observerLock) {
            if (observerJob?.isCompleted == false) return
            lateinit var job: Job
            job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    launch { refresh() }
                    gateway.changes().collectLatest { refresh() }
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
        val snapshot = gateway.read().getOrElse {
            Log.w("AppPermissions", it)
            return
        }
        mutableState.update { current ->
            current.copy(
                missing = snapshot.missing,
                requested = snapshot.requested + current.requested,
                runtimeGranted = snapshot.runtimeGranted,
            )
        }
    }

    suspend fun requested(permission: AppPermission) {
        gateway.markRequested(permission).handleFailure {
            Log.w("AppPermissions", it)
            return
        }
        mutableState.update { current -> current.copy(requested = current.requested + permission) }
    }
}
