package com.zoffl.android.bot.stateful.device

import com.zoffl.android.bot.gateway.device.AdbAuthorizationTimeoutSetting
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.handleFailure
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AdbAuthorizationTimeoutState(val disabled: Boolean = false)

class AdbAuthorizationTimeout(
    private val setting: AdbAuthorizationTimeoutSetting,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private val stateLock = Any()
    private val revision = AtomicLong(0L)
    private val mutableState = MutableStateFlow(AdbAuthorizationTimeoutState())
    val state: StateFlow<AdbAuthorizationTimeoutState> = mutableState.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            setting.changes.collect { disabled ->
                applyObservedChange(disabled)
            }
        }
    }

    fun startObserving() {
        setting.startObserving()
        if (revision.get() == 0L) {
            scope.launch { refresh().handleFailure { } }
        }
    }

    suspend fun refresh(): Result<Boolean, String> {
        val observedRevision = revision.get()
        val result = setting.isDisabled()
        if (result is Result.Success) {
            applyRefreshedReading(observedRevision, result.value)
        }
        return result
    }

    private fun applyObservedChange(disabled: Boolean) {
        synchronized(stateLock) {
            revision.incrementAndGet()
            mutableState.update { it.copy(disabled = disabled) }
        }
    }

    private fun applyRefreshedReading(observedRevision: Long, disabled: Boolean) {
        synchronized(stateLock) {
            if (revision.compareAndSet(observedRevision, observedRevision + 1L)) {
                mutableState.update { it.copy(disabled = disabled) }
            }
        }
    }
}
