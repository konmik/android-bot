package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.gateway.device.AdbAuthorizationTimeoutSetting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class AdbAuthorizationTimeoutState(val disabled: Boolean = false)

class AdbAuthorizationTimeout(private val setting: AdbAuthorizationTimeoutSetting) {
    private val mutableState = MutableStateFlow(AdbAuthorizationTimeoutState())
    val state: StateFlow<AdbAuthorizationTimeoutState> = mutableState.asStateFlow()

    suspend fun observe() {
        setting.observeDisabled().collect { disabled ->
            mutableState.update { AdbAuthorizationTimeoutState(disabled) }
        }
    }

    suspend fun refresh() {
        val disabled = setting.isDisabled()
        mutableState.update { AdbAuthorizationTimeoutState(disabled) }
    }
}
