package com.zoffl.mybot.ui.settings.providerauth

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import androidx.lifecycle.ViewModel
import com.zoffl.mybot.settings.AuthResponse
import com.zoffl.mybot.settings.ProviderAuthState

internal data class ProviderAuthUiState(
    val promptId: String? = null,
    val response: String = "",
    val url: String? = null,
    val userCode: String? = null,
    val linkError: String? = null,
    val copyStatus: String? = null,
)

internal class ProviderAuthViewModel : ViewModel() {
    var state by mutableStateOf(ProviderAuthUiState())
        private set

    fun bind(auth: ProviderAuthState) {
        state = state.copy(promptId = auth.prompt?.id,
            response = if (state.promptId == auth.prompt?.id) state.response else "",
            url = auth.url, userCode = auth.userCode,
            copyStatus = if (state.url == auth.url && state.userCode == auth.userCode) state.copyStatus else null)
    }
    fun response(promptId: String?) = if (state.promptId == promptId) state.response else ""
    fun editResponse(promptId: String?, value: String) { state = state.copy(promptId = promptId, response = value) }
    fun respond(auth: ProviderAuthState, action: AuthResponse) {
        auth.prompt?.let { action(it.id, response(it.id)) }
    }
    fun copyStatus(auth: ProviderAuthState) = state.copyStatus.takeIf { state.url == auth.url && state.userCode == auth.userCode }
    fun openBrowser(url: String, open: (String) -> Unit) {
        try { open(url) }
        catch (_: Exception) { state = state.copy(linkError = "Could not open the browser.") }
    }
    suspend fun copyCode(code: String, copy: suspend (String) -> Unit) =
        copyValue(code, "Code copied to clipboard", copy)

    suspend fun copyUrl(url: String, copy: suspend (String) -> Unit) =
        copyValue(url, "URL copied to clipboard", copy)

    private suspend fun copyValue(value: String, message: String, copy: suspend (String) -> Unit) {
        val targetUrl = state.url
        val targetCode = state.userCode
        copy(value)
        currentCoroutineContext().ensureActive()
        if (state.url == targetUrl && state.userCode == targetCode) state = state.copy(copyStatus = message)
    }
    fun clear() { state = ProviderAuthUiState() }
}
