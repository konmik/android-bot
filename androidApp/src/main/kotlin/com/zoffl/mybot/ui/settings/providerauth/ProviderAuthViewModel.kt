package com.zoffl.mybot.ui.settings.providerauth

import com.zoffl.mybot.result.handleFailure

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.asStateFlow
import com.zoffl.mybot.settings.ProviderAuthState
import com.zoffl.mybot.settings.AuthenticationInteraction
import com.zoffl.mybot.settings.AuthPrompt
import kotlinx.coroutines.channels.Channel
import com.zoffl.mybot.settings.ProviderSession
import com.zoffl.mybot.readiness.Readiness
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
    private val session: ProviderSession,
    private val interaction: ProviderInteraction,
    private val providerId: String,
    private val method: String,
    observationScope: CoroutineScope? = null,
    private val savedState: SavedStateHandle = SavedStateHandle(),
) : ViewModel() {
    private val mutableState = MutableStateFlow(ProviderAuthUiState(
        finished = savedState.get<Boolean>("finished") == true,
        error = if (savedState.get<Boolean>("started") == true && savedState.get<Boolean>("finished") != true)
            "Sign-in was interrupted. Go back and try again." else null,
    ))
    val state = mutableState.asStateFlow()
    private val ui: ProviderAuthUiState get() = state.value
    private val scope = observationScope ?: viewModelScope

    private val answers = Channel<Pair<String, String>>(Channel.UNLIMITED)
    private val authentication = object : AuthenticationInteraction {
        override fun onStateChanged(state: ProviderAuthState) {
            val previous = ui.auth
            bind(state, ui.providerName.ifEmpty { providerId })
            if (state.eventType == "auth_url" && (state.url != previous.url || state.eventType != previous.eventType)) state.url?.let(::openBrowser)
        }
        override suspend fun requestAnswer(prompt: AuthPrompt): String {
            while (true) {
                val (id, answer) = answers.receive()
                if (id == prompt.id) return answer
            }
        }
    }

    fun signIn() {
        if (savedState.get<Boolean>("started") == true) return
        savedState["started"] = true
        scope.launch {
            try {
                session.load().handleFailure { mutableState.update { current -> current.copy(error = it) }; return@launch }
                val catalog = when (val source = session.state.value) {
                    is Readiness.Ready -> source.state.catalog
                    is Readiness.Partial -> source.state.catalog
                    Readiness.Loading, Readiness.NotSetUp -> null
                }
                mutableState.update { it.copy(providerName = catalog?.providers?.firstOrNull { provider -> provider.id == providerId }?.name ?: providerId) }
                session.signIn(providerId, method, authentication).handleFailure { mutableState.update { current -> current.copy(error = it) }; return@launch }
                currentCoroutineContext().ensureActive()
                savedState["finished"] = true
                mutableState.update { it.copy(finished = true) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { mutableState.update { it.copy(error = error.message ?: "Sign-in failed.") } }
        }
    }

    private fun bind(auth: ProviderAuthState, providerName: String) {
        mutableState.update { current -> current.copy(providerName = providerName, auth = auth, error = auth.error ?: current.error, promptId = auth.prompt?.id,
            response = if (current.promptId == auth.prompt?.id) current.response else "",
            url = auth.url, userCode = auth.userCode,
            copyStatus = if (current.url == auth.url && current.userCode == auth.userCode) current.copyStatus else null) }
    }
    fun editResponse(value: String) { mutableState.update { it.copy(promptId = it.auth.prompt?.id, response = value) } }
    fun respond() {
        ui.auth.prompt?.takeIf { ui.auth.submission == null }?.let { prompt -> answers.trySend(prompt.id to if (ui.promptId == prompt.id) ui.response else "") }
    }
    fun choose(promptId: String, optionId: String) {
        val prompt = ui.auth.prompt ?: return
        if (prompt.id == promptId && prompt.type == "select" && prompt.options.any { it.id == optionId }) {
            if (ui.auth.submission == null) answers.trySend(prompt.id to optionId)
        }
    }

    fun openBrowser(url: String) {
        try { interaction.openBrowser(url).handleFailure { mutableState.update { current -> current.copy(linkError = it) } } }
        catch (_: Exception) { mutableState.update { it.copy(linkError = "Could not open the browser.") } }
    }
    fun copyCode(code: String) =
        copyValue(code, "Code copied to clipboard")

    fun copyUrl(url: String) =
        copyValue(url, "URL copied to clipboard")

    private fun copyValue(value: String, message: String) {
        val targetUrl = ui.url
        val targetCode = ui.userCode
        scope.launch {
            interaction.copy(value).handleFailure { mutableState.update { current -> current.copy(linkError = it) }; return@launch }
            currentCoroutineContext().ensureActive()
            mutableState.update { if (it.url == targetUrl && it.userCode == targetCode) it.copy(copyStatus = message) else it }
        }
    }
}
