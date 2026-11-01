package com.zoffl.mybot.ui.chat

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class DictationPhase { Idle, AwaitingPermission, Listening, Finishing }

data class DictationUiState(
    val phase: DictationPhase = DictationPhase.Idle,
    val requestPermission: Boolean = false,
)

class DictationViewModel(context: Context, private val session: DictationSession) : ViewModel() {
    private val context = context.applicationContext
    private val mutableState = MutableStateFlow(DictationUiState())
    val state = mutableState.asStateFlow()
    private var permissionRequest: Any? = null

    init {
        viewModelScope.launch {
            session.state.collect { state ->
                mutableState.value = mutableState.value.copy(phase = when (state) {
                    DictationState.Idle -> DictationPhase.Idle
                    DictationState.AwaitingPermission -> DictationPhase.AwaitingPermission
                    DictationState.Listening -> DictationPhase.Listening
                    DictationState.Finishing -> DictationPhase.Finishing
                }, requestPermission = state == DictationState.AwaitingPermission && mutableState.value.requestPermission)
            }
        }
    }

    fun toggle() {
        permissionRequest = session.toggle(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        mutableState.value = mutableState.value.copy(requestPermission = permissionRequest != null)
    }

    fun consumePermissionRequest() {
        mutableState.value = mutableState.value.copy(requestPermission = false)
    }

    fun permissionResult(granted: Boolean) {
        consumePermissionRequest()
        permissionRequest?.let { session.permissionResult(it, granted) }
        permissionRequest = null
    }
    fun setEnabled(enabled: Boolean) = session.setEnabled(enabled)
    fun setResumed(resumed: Boolean) = session.setResumed(resumed)
    fun cancel() {
        permissionRequest = null
        session.cancel()
    }

    override fun onCleared() = cancel()
}
