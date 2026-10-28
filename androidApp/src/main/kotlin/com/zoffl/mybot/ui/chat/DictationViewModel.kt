package com.zoffl.mybot.ui.chat

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class DictationPhase { Idle, AwaitingPermission, Listening, Finishing }

internal data class DictationUiState(val phase: DictationPhase = DictationPhase.Idle)

internal class DictationViewModel(private val context: Context, private val session: DictationSession) : ViewModel() {
    private val mutableState = MutableStateFlow(DictationUiState())
    val state = mutableState.asStateFlow()
    private var permissionRequest: Any? = null

    init {
        session.observeState { state ->
            mutableState.value = DictationUiState(when (state) {
                DictationState.Idle -> DictationPhase.Idle
                is DictationState.AwaitingPermission -> DictationPhase.AwaitingPermission
                is DictationState.Listening -> DictationPhase.Listening
                is DictationState.Finishing -> DictationPhase.Finishing
            })
        }
    }

    fun toggle(): Boolean {
        permissionRequest = session.toggle(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        return permissionRequest != null
    }

    fun permissionResult(granted: Boolean) {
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
