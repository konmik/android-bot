package com.zoffl.mybot.ui.settings.providerauth

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.result.handleFailure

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
import com.zoffl.mybot.settings.ProviderAuthState
import com.zoffl.mybot.settings.ProviderSessions
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.CancellationException

data class ProviderAuthUiState(
    val providerName: String = "",
    val auth: ProviderAuthState = ProviderAuthState(),
    val finished: Boolean = false,
    val error: String? = null,
    val promptId: String? = null,
    val response: String = "",
    val url: String? = null,
    val userCode: String? = null,
    val linkError: String? = null,
    val copyStatus: String? = null,
)

class ProviderAuthViewModel(
    sessions: ProviderSessions,
    private val service: AppStateService,
    private val interaction: ProviderInteraction,
    private val providerId: String,
    private val method: String,
    observationScope: CoroutineScope? = null,
    private val savedState: SavedStateHandle = SavedStateHandle(),
) : ViewModel() {
    private val opened = sessions.open()
    private val session = (opened as? Result.Success)?.value
    private val mutableState = MutableStateFlow(ProviderAuthUiState(
        finished = savedState.get<Boolean>("finished") == true,
        error = (opened as? Result.Failure)?.error ?: if (savedState.get<Boolean>("started") == true && savedState.get<Boolean>("finished") != true)
            "Sign-in was interrupted. Go back and try again." else null,
    ))
    val state = mutableState.asStateFlow()
    private var ui: ProviderAuthUiState
        get() = state.value
        set(value) { mutableState.value = value }
    private val scope = observationScope ?: viewModelScope

    init {
        scope.launch {
            session?.auth?.collect { bind(it, ui.providerName.ifEmpty { providerId }) }
        }
        scope.launch {
            session?.auth?.map { it.url to it.eventType }?.distinctUntilChanged()?.collect { (url, eventType) ->
                if (eventType == "auth_url") url?.let(::openBrowser)
            }
        }
        if (savedState.get<Boolean>("started") != true) scope.launch {
            savedState["started"] = true
            try {
                val catalog = (session ?: run { mutableState.value = state.value.copy(error = (opened as? Result.Failure)?.error); return@launch }).load().getOrElse { ui = ui.copy(error = it); return@launch }
                ui = ui.copy(providerName = catalog.providers.firstOrNull { it.id == providerId }?.name ?: providerId)
                val authenticated = session.login(providerId, method).getOrElse { ui = ui.copy(error = it); return@launch }
                currentCoroutineContext().ensureActive()
                service.publishCatalog(authenticated)
                savedState["finished"] = true
                ui = ui.copy(finished = true)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { ui = ui.copy(error = error.message ?: "Sign-in failed.") }
        }
    }

    private fun bind(auth: ProviderAuthState, providerName: String) {
        ui = ui.copy(providerName = providerName, auth = auth, promptId = auth.prompt?.id,
            response = if (ui.promptId == auth.prompt?.id) ui.response else "",
            url = auth.url, userCode = auth.userCode,
            copyStatus = if (ui.url == auth.url && ui.userCode == auth.userCode) ui.copyStatus else null)
    }
    fun editResponse(value: String) { ui = ui.copy(promptId = session?.auth?.value?.prompt?.id, response = value) }
    fun respond() {
        session?.auth?.value?.prompt?.let { prompt -> session.respond(prompt.id, if (ui.promptId == prompt.id) ui.response else "").handleFailure { ui = ui.copy(error = it) } }
    }
    fun choose(promptId: String, optionId: String) {
        val prompt = session?.auth?.value?.prompt ?: return
        if (prompt.id == promptId && prompt.type == "select" && prompt.options.any { it.id == optionId }) {
            session.respond(prompt.id, optionId).handleFailure { ui = ui.copy(error = it) }
        }
    }
    override fun onCleared() { session?.close() }

    fun openBrowser(url: String) {
        try { interaction.openBrowser(url).handleFailure { ui = ui.copy(linkError = it) } }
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
            interaction.copy(value).handleFailure { ui = ui.copy(linkError = it); return@launch }
            currentCoroutineContext().ensureActive()
            if (ui.url == targetUrl && ui.userCode == targetCode) ui = ui.copy(copyStatus = message)
        }
    }
}
