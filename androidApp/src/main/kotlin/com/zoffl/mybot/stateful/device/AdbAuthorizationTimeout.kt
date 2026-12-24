package com.zoffl.mybot.stateful.device

import android.util.Log
import com.zoffl.mybot.gateway.device.AdbAuthorizationTimeoutSetting
import com.zoffl.mybot.util.AppDispatchers
import kotlinx.coroutines.CoroutineExceptionHandler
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

data class AdbAuthorizationTimeoutState(val disabled: Boolean = false)

class AdbAuthorizationTimeout(
    private val setting: AdbAuthorizationTimeoutSetting,
    dispatchers: AppDispatchers,
) {
    private val exceptionHandler = CoroutineExceptionHandler { _, error ->
        Log.e("AdbAuthorizationTimeout", "Unexpected ADB timeout observer failure.", error)
    }
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io + exceptionHandler)
    private val observerLock = Any()
    private var observerJob: Job? = null
    private val mutableState = MutableStateFlow(AdbAuthorizationTimeoutState())
    val state: StateFlow<AdbAuthorizationTimeoutState> = mutableState.asStateFlow()

    fun startObserving() {
        val launched = synchronized(observerLock) {
            if (observerJob?.isCompleted == false) return
            lateinit var job: Job
            job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    setting.changesWithInitial().collectLatest { refresh() }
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
        val disabled = setting.isDisabled()
        mutableState.update { it.copy(disabled = disabled) }
    }
}
