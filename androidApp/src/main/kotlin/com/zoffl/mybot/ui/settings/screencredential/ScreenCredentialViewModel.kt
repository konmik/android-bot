package com.zoffl.mybot.ui.settings.screencredential

import com.zoffl.mybot.result.handleFailure

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.settings.ScreenCredentialDraft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import com.zoffl.mybot.settings.ScreenCredentialSettings

data class ScreenCredentialUiState(
    val kind: CredentialKind = CredentialKind.Pin,
    val credentialStatus: CredentialStatus = CredentialStatus.Loading,
    val busy: Boolean = false,
    val message: String? = null,
)

class ScreenCredentialViewModel(service: AppStateService, private val credentials: ScreenCredentialSettings, operationScope: CoroutineScope? = null) : ViewModel() {
    private val scope = operationScope ?: viewModelScope
    private val mutableState = MutableStateFlow(ScreenCredentialUiState(
        kind = (service.state.value.credentialStatus as? CredentialStatus.Stored)?.kind ?: CredentialKind.Pin,
        credentialStatus = service.state.value.credentialStatus))
    val state = mutableState.asStateFlow()
    private var ui: ScreenCredentialUiState
        get() = state.value
        set(value) { mutableState.value = value }

    private var editing = false

    init {
        scope.launch {
            service.state.collect { state ->
                val stored = state.credentialStatus as? CredentialStatus.Stored
                ui = ui.copy(credentialStatus = state.credentialStatus, kind = if (!editing && stored != null) stored.kind else ui.kind)
            }
        }
    }

    fun beginEdit() { editing = true }
    fun selectKind(kind: CredentialKind) { beginEdit(); ui = ui.copy(kind = kind) }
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
    fun reset() {
        editing = false
        ui = ScreenCredentialUiState(kind = (ui.credentialStatus as? CredentialStatus.Stored)?.kind ?: CredentialKind.Pin, credentialStatus = ui.credentialStatus)
    }
}
