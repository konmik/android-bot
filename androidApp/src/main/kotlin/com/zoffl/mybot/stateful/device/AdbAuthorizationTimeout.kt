package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.gateway.device.AdbAuthorizationTimeoutSetting
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
    private val stateful: Stateful<AdbAuthorizationTimeoutState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = AdbAuthorizationTimeoutState(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<AdbAuthorizationTimeoutState> = stateful.state
    private var observing = false

    fun startObserving() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val shouldStart = gate.withLock {
                if (observing) false else { observing = true; true }
            }
            if (!shouldStart) return@launch
            setting.observeDisabled().collect { disabled ->
                gate.withLock { stateful.update { AdbAuthorizationTimeoutState(disabled) } }
            }
        }
    }

    suspend fun refresh() {
        gate.withLock {
            val disabled = setting.isDisabled()
            stateful.update { AdbAuthorizationTimeoutState(disabled) }
        }
    }
}
