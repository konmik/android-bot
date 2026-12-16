package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.gateway.device.AdbAuthorizationTimeoutSetting
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class AdbAuthorizationTimeoutState(val disabled: Boolean = false, val observerToken: String? = null)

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

    fun startObserving() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val token = UUID.randomUUID().toString()
            stateful.update {
                if (observerToken != null) this else copy(observerToken = token)
            }
            if (state.value.observerToken != token) return@launch
            setting.observeDisabled().collect { disabled ->
                gate.withLock { stateful.update { copy(disabled = disabled) } }
            }
        }
    }

    suspend fun refresh() {
        gate.withLock {
            val disabled = setting.isDisabled()
            stateful.update { copy(disabled = disabled) }
        }
    }
}
