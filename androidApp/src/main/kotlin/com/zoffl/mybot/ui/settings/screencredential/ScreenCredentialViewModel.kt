package com.zoffl.mybot.ui.settings.screencredential

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.CredentialKind
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow

sealed interface ScreenCredentialUiState {
    data object Loading : ScreenCredentialUiState
    data object NotSetUp : ScreenCredentialUiState
    data class Saved(val kind: CredentialKind) : ScreenCredentialUiState
    data class NeedsAttention(val kind: CredentialKind?) : ScreenCredentialUiState
}

private fun screenCredentialUiState(status: CredentialStatus): ScreenCredentialUiState = when (status) {
    Readiness.Loading -> ScreenCredentialUiState.Loading
    Readiness.NotSetUp -> ScreenCredentialUiState.NotSetUp
    is Readiness.Ready -> ScreenCredentialUiState.Saved(status.state.kind)
    is Readiness.Partial -> ScreenCredentialUiState.NeedsAttention(status.state.kind)
}

class ScreenCredentialViewModel(private val credentials: ScreenCredentials) : ViewModel() {
    private val stateful: Stateful<ScreenCredentialUiState> = stateful(
        scope = viewModelScope,
        initial = screenCredentialUiState(credentials.state.value),
        reduce = { screenCredentialUiState(it) },
        combined = credentials.state,
    )
    val state: StateFlow<ScreenCredentialUiState> = stateful.state

    suspend fun save(kind: CredentialKind, secret: String): Result<String, String> {
        val result = captureResult(SAVE_ERROR) { credentials.save(kind, secret) }.flatMap { saved ->
            when (saved) {
                is Result.Success -> Result.Success("Screen credential saved.")
                is Result.Failure -> Result.Failure(SAVE_ERROR)
            }
        }
        currentCoroutineContext().ensureActive()
        return result
    }

    suspend fun remove(): Result<String, String> {
        val result = captureResult(REMOVE_ERROR) { credentials.remove() }.flatMap { removed ->
            when (removed) {
                is Result.Success -> Result.Success("Screen credential removed.")
                is Result.Failure -> Result.Failure(REMOVE_ERROR)
            }
        }
        currentCoroutineContext().ensureActive()
        return result
    }

    companion object {
        private const val SAVE_ERROR = "Could not save. Use a PIN with 4 to 64 digits or a password with supported keyboard characters."
        private const val REMOVE_ERROR = "Could not remove the screen credential."
    }
}
