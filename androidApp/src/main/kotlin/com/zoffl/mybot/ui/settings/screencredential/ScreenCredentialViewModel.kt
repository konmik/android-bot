package com.zoffl.mybot.ui.settings.screencredential

import com.zoffl.mybot.util.handleFailure

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.settings.ScreenCredentialDraft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import com.zoffl.mybot.stateful.settings.ScreenCredentials

data class ScreenCredentialUiState(
    val kind: CredentialKind = CredentialKind.Pin,
    val credentialStatus: CredentialStatus = Readiness.Loading,
    val busy: Boolean = false,
    val message: String? = null,
)

private data class ScreenCredentialEditState(
    val kind: CredentialKind? = null, val busy: Boolean = false, val message: String? = null,
)

private fun screenCredentialState(status: CredentialStatus, edit: ScreenCredentialEditState) = ScreenCredentialUiState(
    kind = edit.kind ?: when (status) {
        is Readiness.Ready -> status.state.kind
        is Readiness.Partial -> status.state.kind ?: CredentialKind.Pin
        Readiness.Loading, Readiness.NotSetUp -> CredentialKind.Pin
    },
    credentialStatus = status, busy = edit.busy, message = edit.message,
)

class ScreenCredentialViewModel(private val credentials: ScreenCredentials, operationScope: CoroutineScope? = null) : ViewModel() {
    constructor(credentials: ScreenCredentials) : this(credentials, null)

    private val scope = operationScope ?: viewModelScope
    private val local = MutableStateFlow(ScreenCredentialEditState())
    val state: StateFlow<ScreenCredentialUiState> = combine(credentials.state, local, ::screenCredentialState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, screenCredentialState(credentials.state.value, local.value))
    private var ui: ScreenCredentialEditState
        get() = local.value
        set(value) { local.value = value }

    fun beginEdit() { ui = ui.copy(kind = screenCredentialState(credentials.state.value, ui).kind) }
    fun selectKind(kind: CredentialKind) { ui = ui.copy(kind = kind) }
    fun save(draft: ScreenCredentialDraft) {
        if (ui.busy || !scope.isActive) { draft.close(); return }
        ui = ui.copy(busy = true, message = null)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                credentials.save(draft).handleFailure { ui = ui.copy(message = "Could not save. Use a PIN with 4 to 64 digits or a password with supported keyboard characters."); return@launch }
                currentCoroutineContext().ensureActive()
                ui = ui.copy(message = "Screen credential saved.")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                ui = ui.copy(message = "Could not save. Use a PIN with 4 to 64 digits or a password with supported keyboard characters.")
            } finally { draft.close(); ui = ui.copy(busy = false) }
        }
    }
    fun remove() {
        if (ui.busy || !scope.isActive) return
        ui = ui.copy(busy = true, message = null)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                credentials.remove().handleFailure { ui = ui.copy(message = "Could not remove the screen credential."); return@launch }
                currentCoroutineContext().ensureActive()
                ui = ui.copy(message = "Screen credential removed.")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { ui = ui.copy(message = "Could not remove the screen credential.") }
            finally { ui = ui.copy(busy = false) }
        }
    }
    fun reset() { ui = ScreenCredentialEditState() }
}
