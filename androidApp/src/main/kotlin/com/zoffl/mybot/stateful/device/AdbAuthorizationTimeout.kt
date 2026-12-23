package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.gateway.device.AdbAuthorizationTimeoutSetting
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Stateful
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

data class AdbAuthorizationTimeoutState(val disabled: Boolean = false)

class AdbAuthorizationTimeout(
    private val setting: AdbAuthorizationTimeoutSetting,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val gate = Mutex()
    private val observerLock = Any()
    private var observerJob: Job? = null
    private val stateful: Stateful<AdbAuthorizationTimeoutState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = AdbAuthorizationTimeoutState(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<AdbAuthorizationTimeoutState> = stateful.state

    fun startObserving() {
        val launched = synchronized(observerLock) {
            if (observerJob?.isCompleted == false) return
            lateinit var job: Job
            job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    setting.changes().collect { refresh() }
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
        gate.withLock {
            val disabled = setting.isDisabled()
            stateful.update { copy(disabled = disabled) }
        }
    }
}
