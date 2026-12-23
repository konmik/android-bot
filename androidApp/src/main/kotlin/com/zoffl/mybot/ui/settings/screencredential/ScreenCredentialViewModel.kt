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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

enum class ScreenCredentialAction { Saving, Removing }

sealed interface ScreenCredentialUiState {
    data object Loading : ScreenCredentialUiState
    data class Ready(
        val selectedKind: CredentialKind,
        @StringRes val statusMessageRes: Int,
        val canRemove: Boolean,
        val activeAction: ScreenCredentialAction? = null,
        @StringRes val feedbackMessageRes: Int? = null,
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

private fun projectCredentialUiState(
    previous: ScreenCredentialUiState?,
    status: CredentialStatus,
): ScreenCredentialUiState {
    if (status == Readiness.Loading) return ScreenCredentialUiState.Loading
    val prior = previous as? ScreenCredentialUiState.Ready
    return ScreenCredentialUiState.Ready(
        selectedKind = prior?.selectedKind ?: defaultCredentialKind(status),
        statusMessageRes = statusMessageResOf(status),
        canRemove = status !is Readiness.NotSetUp,
        activeAction = prior?.activeAction,
        feedbackMessageRes = prior?.feedbackMessageRes,
    )
}

class ScreenCredentialViewModel(private val credentials: ScreenCredentials) : ViewModel() {
    private val actionGate = Mutex()
    private val stateful: Stateful<ScreenCredentialUiState> = stateful(
        scope = viewModelScope,
        initial = projectCredentialUiState(previous = null, status = credentials.state.value),
        reduce = { status -> projectCredentialUiState(previous = this, status = status) },
        combined = credentials.state,
    )
    val state: StateFlow<ScreenCredentialUiState> = stateful.state

    init {
        viewModelScope.launch { credentials.initialize() }
    }

    fun selectKind(kind: CredentialKind) {
        stateful.update {
            if (this is ScreenCredentialUiState.Ready && activeAction == null) copy(selectedKind = kind) else this
        }
    }

    fun save(secret: String) {
        val current = state.value as? ScreenCredentialUiState.Ready ?: return
        if (current.activeAction != null || !actionGate.tryLock()) return
        val kind = current.selectedKind
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                stateful.update {
                    if (this is ScreenCredentialUiState.Ready) {
                        copy(activeAction = ScreenCredentialAction.Saving, feedbackMessageRes = null)
                    } else {
                        this
                    }
                }
                val saved = captureResult("Could not save the screen credential.") {
                    credentials.save(kind, secret)
                }.flatMap { it }
                val messageRes = if (saved is Result.Success) {
                    R.string.screen_credential_saved
                } else {
                    R.string.screen_credential_error_save
                }
                stateful.update {
                    if (this is ScreenCredentialUiState.Ready) {
                        copy(
                            selectedKind = if (saved is Result.Success) kind else selectedKind,
                            activeAction = null,
                            feedbackMessageRes = messageRes,
                        )
                    } else {
                        this
                    }
                }
            } finally {
                stateful.update {
                    if (this is ScreenCredentialUiState.Ready && activeAction != null) copy(activeAction = null) else this
                }
                actionGate.unlock()
            }
        }
    }

    fun remove() {
        val current = state.value as? ScreenCredentialUiState.Ready ?: return
        if (!current.canRemove || current.activeAction != null || !actionGate.tryLock()) return
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                stateful.update {
                    if (this is ScreenCredentialUiState.Ready) {
                        copy(activeAction = ScreenCredentialAction.Removing, feedbackMessageRes = null)
                    } else {
                        this
                    }
                }
                val removed = captureResult("Could not remove the screen credential.") {
                    credentials.remove()
                }.flatMap { it }
                val messageRes = if (removed is Result.Success) {
                    R.string.screen_credential_removed
                } else {
                    R.string.screen_credential_error_remove
                }
                stateful.update {
                    if (this is ScreenCredentialUiState.Ready) {
                        copy(
                            selectedKind = if (removed is Result.Success) CredentialKind.Pin else selectedKind,
                            activeAction = null,
                            feedbackMessageRes = messageRes,
                        )
                    } else {
                        this
                    }
                }
            } finally {
                stateful.update {
                    if (this is ScreenCredentialUiState.Ready && activeAction != null) copy(activeAction = null) else this
                }
                actionGate.unlock()
            }
        }
    }
}
