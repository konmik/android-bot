package com.zoffl.mybot.ui.settings.screencredential

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.CredentialKind
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

sealed interface ScreenCredentialUiState {
    data object Loading : ScreenCredentialUiState
    data class Ready(
        val defaultKind: CredentialKind,
        @StringRes val statusMessageRes: Int,
        val canRemove: Boolean,
    ) : ScreenCredentialUiState
}

private fun defaultCredentialKind(status: CredentialStatus): CredentialKind = when (status) {
    Readiness.Loading, Readiness.NotSetUp -> CredentialKind.Pin
    is Readiness.Ready -> status.state.kind
    is Readiness.Partial -> status.state.kind ?: CredentialKind.Pin
}

@StringRes
private fun savedCredentialMessageRes(kind: CredentialKind): Int = when (kind) {
    CredentialKind.Pin -> R.string.screen_credential_status_pin_saved
    CredentialKind.Password -> R.string.screen_credential_status_password_saved
    CredentialKind.None -> R.string.screen_credential_status_none_saved
}

@StringRes
private fun statusMessageResOf(status: CredentialStatus): Int = when (status) {
    Readiness.Loading, Readiness.NotSetUp -> R.string.screen_credential_status_none
    is Readiness.Ready -> savedCredentialMessageRes(status.state.kind)
    is Readiness.Partial -> R.string.screen_credential_status_unconfirmed
}

private fun projectCredentialUiState(status: CredentialStatus): ScreenCredentialUiState {
    if (status == Readiness.Loading) return ScreenCredentialUiState.Loading
    return ScreenCredentialUiState.Ready(
        defaultKind = defaultCredentialKind(status),
        statusMessageRes = statusMessageResOf(status),
        canRemove = status !is Readiness.NotSetUp,
    )
}

class ScreenCredentialViewModel(private val credentials: ScreenCredentials) : ViewModel() {
    private val stateful: Stateful<ScreenCredentialUiState> = stateful(
        scope = viewModelScope,
        initial = projectCredentialUiState(credentials.state.value),
        reduce = { status -> projectCredentialUiState(status) },
        combined = credentials.state,
    )
    val state: StateFlow<ScreenCredentialUiState> = stateful.state

    init {
        viewModelScope.launch { credentials.initialize() }
    }

    suspend fun save(kind: CredentialKind, secret: String): Result<Int, Int> {
        val saved = captureResult("Could not save the screen credential.") {
            credentials.save(kind, secret)
        }.flatMap { it }
        return when (saved) {
            is Result.Success -> Result.Success(R.string.screen_credential_saved)
            is Result.Failure -> Result.Failure(R.string.screen_credential_error_save)
        }
    }

    suspend fun remove(): Result<Int, Int> {
        val removed = captureResult("Could not remove the screen credential.") {
            credentials.remove()
        }.flatMap { it }
        return when (removed) {
            is Result.Success -> Result.Success(R.string.screen_credential_removed)
            is Result.Failure -> Result.Failure(R.string.screen_credential_error_remove)
        }
    }
}
