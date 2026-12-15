package com.zoffl.mybot.stateful.permissions

import android.util.Log
import com.zoffl.mybot.gateway.permissions.AndroidPermissions
import com.zoffl.mybot.gateway.permissions.AppPermission
import com.zoffl.mybot.gateway.permissions.AppPermissionState
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class AppPermissions(
    private val gateway: AndroidPermissions,
    ioDispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val revision = AtomicLong(0L)
    private val mutableState = MutableStateFlow(AppPermissionState(missing = emptyList()))
    val state: StateFlow<AppPermissionState> = mutableState.asStateFlow()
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
            mutableState.update { current ->
                snapshot.copy(requested = snapshot.requested + current.requested)
            }
        }
    }

    suspend fun requested(permission: AppPermission) {
        revision.incrementAndGet()
        mutableState.update { it.copy(requested = it.requested + permission) }
        gateway.markRequested(permission).handleFailure { Log.w("AppPermissions", it) }
    }
}
