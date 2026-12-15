package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.gateway.device.AdbAuthorizationTimeoutSetting
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class AdbAuthorizationTimeoutState(val disabled: Boolean = false)

class AdbAuthorizationTimeout(
    private val setting: AdbAuthorizationTimeoutSetting,
    ioDispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val gate = Mutex()
    private val mutableState = MutableStateFlow(AdbAuthorizationTimeoutState())
    val state: StateFlow<AdbAuthorizationTimeoutState> = mutableState.asStateFlow()
    private var observing = false

    fun startObserving() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val shouldStart = gate.withLock {
                if (observing) false else { observing = true; true }
            }
            if (!shouldStart) return@launch
            setting.observeDisabled().collect { disabled ->
                gate.withLock { mutableState.update { AdbAuthorizationTimeoutState(disabled) } }
            }
        }
    }

    suspend fun refresh() {
        gate.withLock {
            val disabled = setting.isDisabled()
            mutableState.update { AdbAuthorizationTimeoutState(disabled) }
        }
    }
}
