package com.zoffl.mybot.ui.settings.providerauth

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.zoffl.mybot.settings.AuthResponse
import com.zoffl.mybot.settings.ProviderAuthState

internal data class ProviderAuthUiState(
    val providerName: String = "",
    val promptId: String? = null,
    val response: String = "",
    val url: String? = null,
    val userCode: String? = null,
    val linkError: String? = null,
    val copyStatus: String? = null,
)

internal class ProviderAuthViewModel(service: AppStateService, private val interaction: ProviderInteraction, private val providerId: String, observationScope: CoroutineScope? = null) : ViewModel() {
    val appState = service.state
    private val mutableState = MutableStateFlow(ProviderAuthUiState())
    val state = mutableState.asStateFlow()
    private var ui: ProviderAuthUiState
        get() = state.value
        set(value) { mutableState.value = value }
    private val scope = observationScope ?: viewModelScope

    init {
        scope.launch {
            appState.collect { bind(it.providerAuth, it.settingsCatalog?.providers?.firstOrNull { provider -> provider.id == providerId }?.name ?: providerId) }
        }
        scope.launch {
            appState.map { it.providerAuth.url to it.providerAuth.eventType }.distinctUntilChanged().collect { (url, eventType) ->
                if (eventType == "auth_url") url?.let(::openBrowser)
            }
        }
    }

    private fun bind(auth: ProviderAuthState, providerName: String) {
        ui = ui.copy(providerName = providerName, promptId = auth.prompt?.id,
            response = if (ui.promptId == auth.prompt?.id) ui.response else "",
            url = auth.url, userCode = auth.userCode,
            copyStatus = if (ui.url == auth.url && ui.userCode == auth.userCode) ui.copyStatus else null)
    }
    fun editResponse(value: String) { ui = ui.copy(promptId = appState.value.providerAuth.prompt?.id, response = value) }
    fun respond(action: AuthResponse) {
        appState.value.providerAuth.prompt?.let { prompt -> action(prompt.id, if (ui.promptId == prompt.id) ui.response else "") }
    }
    fun choose(promptId: String, optionId: String, action: AuthResponse) {
        val prompt = appState.value.providerAuth.prompt ?: return
        if (prompt.id == promptId && prompt.type == "select" && prompt.options.any { it.id == optionId }) {
            action(prompt.id, optionId)
        }
    }
    fun openBrowser(url: String) {
        try { interaction.openBrowser(url) }
        catch (_: Exception) { ui = ui.copy(linkError = "Could not open the browser.") }
    }
    fun copyCode(code: String) =
        copyValue(code, "Code copied to clipboard")

    fun copyUrl(url: String) =
        copyValue(url, "URL copied to clipboard")

    private fun copyValue(value: String, message: String) {
        val targetUrl = ui.url
        val targetCode = ui.userCode
        scope.launch {
            interaction.copy(value)
            currentCoroutineContext().ensureActive()
            if (ui.url == targetUrl && ui.userCode == targetCode) ui = ui.copy(copyStatus = message)
        }
    }
}
