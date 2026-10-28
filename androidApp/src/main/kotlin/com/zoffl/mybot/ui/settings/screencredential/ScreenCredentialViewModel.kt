package com.zoffl.mybot.ui.settings.screencredential

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.settings.ScreenCredentialDraft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal data class ScreenCredentialUiState(
    val kind: CredentialKind = CredentialKind.Pin,
    val busy: Boolean = false,
    val message: String? = null,
)

internal class ScreenCredentialViewModel : ViewModel() {
    var state by mutableStateOf(ScreenCredentialUiState())
        private set

    fun selectKind(kind: CredentialKind) { state = state.copy(kind = kind) }
    fun save(scope: CoroutineScope, draft: ScreenCredentialDraft, action: suspend (ScreenCredentialDraft) -> Unit) {
        if (state.busy || !scope.isActive) { draft.close(); return }
        state = state.copy(busy = true, message = null)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                action(draft)
                currentCoroutineContext().ensureActive()
                state = state.copy(message = "Screen credential saved.")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                state = state.copy(message = "Could not save. Use a PIN with 4 to 64 digits or a password with supported keyboard characters.")
            } finally { draft.close(); state = state.copy(busy = false) }
        }
    }
    fun remove(scope: CoroutineScope, action: suspend () -> Unit) {
        if (state.busy || !scope.isActive) return
        state = state.copy(busy = true, message = null)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                action()
                currentCoroutineContext().ensureActive()
                state = state.copy(message = "Screen credential removed.")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { state = state.copy(message = "Could not remove the screen credential.") }
            finally { state = state.copy(busy = false) }
        }
    }
    fun reset() { state = ScreenCredentialUiState() }
}
