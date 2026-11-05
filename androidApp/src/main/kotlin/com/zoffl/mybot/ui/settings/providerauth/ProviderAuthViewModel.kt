package com.zoffl.mybot.ui.settings.providerauth

import com.zoffl.mybot.util.handleFailure

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.asStateFlow
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.stateful.settings.AuthenticationInteraction
import com.zoffl.mybot.gateway.settings.AuthPrompt
import kotlinx.coroutines.channels.Channel
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.readiness.Readiness
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.CancellationException
import com.zoffl.mybot.gateway.settings.AndroidProviderInteraction

enum class ProviderDefaultSelection { None, Saving, Failed }

data class ProviderAuthUiState(
    val providerName: String = "",
    val auth: ProviderAuthState = ProviderAuthState(),
    val finished: Boolean = false,
    val error: String? = null,
    val response: String = "",
    val linkError: String? = null,
    val copyStatus: String? = null,
    val defaultSelection: ProviderDefaultSelection = ProviderDefaultSelection.None,
)

class ProviderAuthViewModel(
    private val session: ProviderModelsClient,
    private val interaction: AndroidProviderInteraction,
    observationScope: CoroutineScope? = null,
    private val savedState: SavedStateHandle = SavedStateHandle(),
) : ViewModel() {
    constructor(session: ProviderModelsClient, interaction: AndroidProviderInteraction, savedState: SavedStateHandle) : this(session, interaction, null, savedState)

    private val providerId = savedState.get<String>("provider")!!
    private val method = savedState.get<String>("method")!!
    private val mutableState = MutableStateFlow(ProviderAuthUiState(
        finished = savedState.get<Boolean>("finished") == true,
        error = if (savedState.get<Boolean>("started") == true && savedState.get<Boolean>("authenticated") != true && savedState.get<Boolean>("finished") != true)
            "Sign-in was interrupted. Go back and try again." else null,
    ))
    val state = mutableState.asStateFlow()
    private val ui: ProviderAuthUiState get() = state.value
    private val scope = observationScope ?: viewModelScope

    private val answers = Channel<Pair<String, String>>(Channel.UNLIMITED)
    private val authentication = AuthenticationInteraction(
        onStateChanged = { state ->
            val previous = ui.auth
            bind(state, ui.providerName.ifEmpty { providerId })
            if (state.eventType == "auth_url" && (state.url != previous.url || state.eventType != previous.eventType)) state.url?.let(::openBrowser)
        },
        requestAnswer = ::requestAnswer,
    )

    private suspend fun requestAnswer(prompt: AuthPrompt): String {
        while (true) {
            val (id, answer) = answers.receive()
            if (id == prompt.id) return answer
        }
    }

    fun signIn() {
        if (ui.finished) return
        if (savedState.get<Boolean>("authenticated") == true) {
            retryDefaultSelection()
            return
        }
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
                savedState.get<Boolean>("use-as-default")?.let { selected ->
                    savedState["use-as-default"] = selected || catalog?.providers?.none { it.configured } == true
                }
                session.signIn(providerId, method, authentication).handleFailure { mutableState.update { current -> current.copy(error = it) }; return@launch }
                currentCoroutineContext().ensureActive()
                savedState["authenticated"] = true
                completeSelection()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { mutableState.update { it.copy(error = error.message ?: "Sign-in failed.") } }
        }
    }

    fun retryDefaultSelection() {
        if (savedState.get<Boolean>("authenticated") != true || ui.finished || ui.defaultSelection == ProviderDefaultSelection.Saving) return
        mutableState.update { it.copy(defaultSelection = ProviderDefaultSelection.Saving, error = null) }
        scope.launch { completeSelection() }
    }

    private suspend fun completeSelection() {
        if (savedState.get<Boolean>("use-as-default") == true) {
            mutableState.update { it.copy(defaultSelection = ProviderDefaultSelection.Saving, auth = ProviderAuthState(), error = null) }
            try {
                session.selectProviderDefault(providerId).handleFailure {
                    mutableState.update { current -> current.copy(defaultSelection = ProviderDefaultSelection.Failed, error = it) }
                    return
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                mutableState.update { it.copy(defaultSelection = ProviderDefaultSelection.Failed, error = error.message ?: "Could not select the default provider.") }
                return
            }
        }
        currentCoroutineContext().ensureActive()
        savedState["finished"] = true
        mutableState.update { it.copy(finished = true, defaultSelection = ProviderDefaultSelection.None) }
    }

    private fun bind(auth: ProviderAuthState, providerName: String) {
        mutableState.update { current -> current.copy(providerName = providerName, auth = auth, error = auth.error ?: current.error,
            response = if (current.auth.prompt?.id == auth.prompt?.id) current.response else "",
            copyStatus = if (current.auth.url == auth.url && current.auth.userCode == auth.userCode) current.copyStatus else null) }
    }
    fun editResponse(value: String) { mutableState.update { it.copy(response = value) } }
    fun respond() {
        val current = ui
        current.auth.prompt?.takeIf { current.auth.submission == null }?.let { prompt -> answers.trySend(prompt.id to current.response) }
    }
    fun choose(promptId: String, optionId: String) {
        val current = ui
        val prompt = current.auth.prompt ?: return
        if (prompt.id == promptId && prompt.type == "select" && prompt.options.any { it.id == optionId }) {
            if (current.auth.submission == null) answers.trySend(prompt.id to optionId)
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
        val target = ui.auth
        scope.launch {
            interaction.copy(value).handleFailure { mutableState.update { current -> current.copy(linkError = it) }; return@launch }
            currentCoroutineContext().ensureActive()
            mutableState.update { if (it.auth.url == target.url && it.auth.userCode == target.userCode) it.copy(copyStatus = message) else it }
        }
    }
}
