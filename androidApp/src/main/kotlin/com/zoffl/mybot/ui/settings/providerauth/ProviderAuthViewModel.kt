package com.zoffl.mybot.ui.settings.providerauth

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.AndroidProviderInteraction
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderAuthentication
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ProviderAuthUiState(
    val providerName: String = "",
    val auth: ProviderAuthState = ProviderAuthState(),
    val finished: Boolean = false,
    val error: String? = null,
    val response: String = "",
    val linkError: String? = null,
    val copyStatus: String? = null,
    val cancelling: Boolean = false,
)

class ProviderAuthViewModel(
    private val session: ProviderModelsClient,
    private val authentication: ProviderAuthentication,
    private val interaction: AndroidProviderInteraction,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private val providerId = savedState.get<String>("provider")!!
    private val method = savedState.get<String>("method")!!
    private val draftId = savedState.get<String>("draft-id")
    private val mutableState = MutableStateFlow(ProviderAuthUiState(
        finished = savedState.get<Boolean>("finished") == true,
        error = if (savedState.get<Boolean>("started") == true && savedState.get<Boolean>("finished") != true)
            "Sign-in was interrupted. Go back and try again." else null,
    ))
    val state = mutableState.asStateFlow()
    private val ui: ProviderAuthUiState get() = state.value
    private var signInJob: Job? = null

    fun signIn() {
        if (ui.finished || ui.cancelling || savedState.get<Boolean>("started") == true) return
        savedState["started"] = true
        signInJob = viewModelScope.launch {
            var observation: Job? = null
            try {
                session.load().handleFailure { mutableState.update { current -> current.copy(error = it) }; return@launch }
                val catalog = when (val source = session.state.value) {
                    is Readiness.Ready -> source.state.catalog
                    is Readiness.Partial -> source.state.catalog
                    Readiness.Loading, Readiness.NotSetUp -> null
                }
                mutableState.update { it.copy(providerName = catalog?.providers?.firstOrNull { provider -> provider.id == providerId }?.name ?: providerId) }
                observation = launch(start = CoroutineStart.UNDISPATCHED) {
                    authentication.state.collect { auth ->
                        val previous = ui.auth
                        bind(auth, ui.providerName.ifEmpty { providerId })
                        if (auth.eventType == "auth_url" && (auth.url != previous.url || auth.eventType != previous.eventType)) auth.url?.let(::openBrowser)
                    }
                }
                val result = authentication.signIn(providerId, method, draftId)
                result.handleFailure {
                    mutableState.update { current -> current.copy(error = it) }
                    return@launch
                }
                currentCoroutineContext().ensureActive()
                savedState["finished"] = true
                mutableState.update { it.copy(finished = true) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutableState.update { it.copy(error = error.message ?: "Sign-in failed.") }
            } finally {
                observation?.cancel()
                mutableState.update { it.copy(auth = ProviderAuthState()) }
            }
        }
    }

    fun cancel(onBack: () -> Unit) {
        if (ui.cancelling) return
        if (draftId == null) {
            signInJob?.cancel()
            onBack()
            return
        }
        savedState["finished"] = false
        mutableState.update { it.copy(cancelling = true, finished = false, error = null) }
        viewModelScope.launch {
            signInJob?.cancelAndJoin()
            session.discardProvider(draftId).handleFailure {
                mutableState.update { current -> current.copy(cancelling = false, error = it) }
                return@launch
            }
            onBack()
        }
    }

    private fun bind(auth: ProviderAuthState, providerName: String) {
        mutableState.update { current ->
            current.copy(
                providerName = providerName,
                auth = auth,
                error = auth.error ?: current.error,
                response = if (current.auth.prompt?.id == auth.prompt?.id) current.response else "",
                copyStatus = if (current.auth.url == auth.url && current.auth.userCode == auth.userCode) current.copyStatus else null,
            )
        }
    }

    fun editResponse(value: String) { mutableState.update { it.copy(response = value) } }

    fun respond() {
        val current = ui
        current.auth.prompt?.takeIf { current.auth.submission == null }?.let { prompt ->
            authentication.respond(prompt.id, current.response).handleFailure { }
        }
    }

    fun choose(promptId: String, optionId: String) {
        val current = ui
        val prompt = current.auth.prompt ?: return
        if (prompt.id == promptId && prompt.type == "select" && prompt.options.any { it.id == optionId }) {
            if (current.auth.submission == null) authentication.respond(prompt.id, optionId).handleFailure { }
        }
    }

    fun openBrowser(url: String) {
        try { interaction.openBrowser(url).handleFailure { mutableState.update { current -> current.copy(linkError = it) } } }
        catch (_: Exception) { mutableState.update { it.copy(linkError = "Could not open the browser.") } }
    }

    fun copyCode(code: String) = copyValue(code, "Code copied to clipboard")

    fun copyUrl(url: String) = copyValue(url, "URL copied to clipboard")

    private fun copyValue(value: String, message: String) {
        val target = ui.auth
        viewModelScope.launch {
            interaction.copy(value).handleFailure { mutableState.update { current -> current.copy(linkError = it) }; return@launch }
            currentCoroutineContext().ensureActive()
            mutableState.update { if (it.auth.url == target.url && it.auth.userCode == target.userCode) it.copy(copyStatus = message) else it }
        }
    }
}
