package com.zoffl.mybot.ui.settings.providereditor

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderMethod
import com.zoffl.mybot.stateful.settings.PreparedAuthAnswer
import com.zoffl.mybot.stateful.settings.ProviderAuthState
import com.zoffl.mybot.stateful.settings.ProviderAuthentication
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.availableDefaultModel
import com.zoffl.mybot.stateful.settings.catalog
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.fold
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface ProviderKeyPrompt {
    data object Idle : ProviderKeyPrompt
    data object Waiting : ProviderKeyPrompt
    data class Prepared(val prompt: AuthPrompt) : ProviderKeyPrompt
    data class Active(val prompt: AuthPrompt) : ProviderKeyPrompt
}

data class ProviderEditorLocal(
    val loading: Boolean = true,
    val connectingKey: Boolean = false,
    val connectingKeyToken: String? = null,
    val error: UiText? = null,
    val initialKeyPrompt: AuthPrompt? = null,
    val keyLoadError: UiText? = null,
)

sealed interface ProviderEditorUiState {
    data class Loading(
        val draftId: String,
        val provider: ModelProvider? = null,
        val local: ProviderEditorLocal = ProviderEditorLocal(),
    ) : ProviderEditorUiState

    data class Ready(
        val draftId: String,
        val provider: ModelProvider,
        val firstProvider: Boolean,
        val currentDefault: Boolean,
        val draftConnected: Boolean,
        val keyPrompt: ProviderKeyPrompt,
        val error: UiText? = null,
        val keyLoadError: UiText? = null,
        val local: ProviderEditorLocal = ProviderEditorLocal(),
    ) : ProviderEditorUiState

    data class Unavailable(
        val draftId: String,
        val error: UiText,
        val local: ProviderEditorLocal = ProviderEditorLocal(),
    ) : ProviderEditorUiState
}

val ProviderEditorUiState.draftId: String
    get() = when (this) {
        is ProviderEditorUiState.Loading -> draftId
        is ProviderEditorUiState.Ready -> draftId
        is ProviderEditorUiState.Unavailable -> draftId
    }

val ProviderEditorUiState.local: ProviderEditorLocal
    get() = when (this) {
        is ProviderEditorUiState.Loading -> local
        is ProviderEditorUiState.Ready -> local
        is ProviderEditorUiState.Unavailable -> local
    }

private fun findProvider(catalog: ProviderCatalog?, providerId: String): ModelProvider? {
    if (catalog == null) return null
    for (provider in catalog.providers) {
        if (provider.id == providerId) return provider
    }
    return null
}

private fun hasOtherConfiguredProvider(catalog: ProviderCatalog, providerId: String): Boolean {
    for (provider in catalog.providers) {
        if (provider.configured && provider.id != providerId) return true
    }
    return false
}

private fun isFirstProvider(catalog: ProviderCatalog, defaultProvider: String?, providerId: String): Boolean =
    defaultProvider == null && !hasOtherConfiguredProvider(catalog, providerId)

private fun activeConnectingPrompt(activeAuth: ProviderAuthState.Active?): ProviderKeyPrompt {
    val activePrompt = activeAuth?.activePrompt
    val prompt = if (activePrompt != null && !activePrompt.submitting) activePrompt.prompt else null
    return if (prompt != null) ProviderKeyPrompt.Active(prompt) else ProviderKeyPrompt.Waiting
}

private fun resolveKeyPrompt(
    connected: Boolean,
    local: ProviderEditorLocal,
    activeAuth: ProviderAuthState.Active?,
): ProviderKeyPrompt = when {
    connected -> ProviderKeyPrompt.Idle
    local.connectingKey -> activeConnectingPrompt(activeAuth)
    local.initialKeyPrompt != null -> ProviderKeyPrompt.Prepared(local.initialKeyPrompt)
    else -> ProviderKeyPrompt.Idle
}

private fun resolveEditorError(
    local: ProviderEditorLocal,
    activeAuth: ProviderAuthState.Active?,
): UiText? {
    val authError = if (local.connectingKey) activeAuth?.activePrompt?.error?.let(UiText::Literal) else null
    return authError ?: local.error
}

private fun unavailableEditorState(
    draftId: String,
    local: ProviderEditorLocal,
): ProviderEditorUiState.Unavailable = ProviderEditorUiState.Unavailable(
    draftId,
    local.error ?: UiText.Resource(R.string.providers_dialog_setup_unavailable),
    local,
)

private fun buildReadyEditorState(
    providerId: String,
    draftId: String,
    catalog: ProviderCatalog,
    provider: ModelProvider,
    auth: ProviderAuthState,
    local: ProviderEditorLocal,
): ProviderEditorUiState.Ready {
    val connected = catalog.connectedDraftId == draftId
    val defaultProvider = catalog.availableDefaultModel()?.provider
    val activeAuth = auth as? ProviderAuthState.Active
    return ProviderEditorUiState.Ready(
        draftId = draftId,
        provider = provider,
        firstProvider = isFirstProvider(catalog, defaultProvider, providerId),
        currentDefault = defaultProvider == providerId,
        draftConnected = connected,
        keyPrompt = resolveKeyPrompt(connected, local, activeAuth),
        error = resolveEditorError(local, activeAuth),
        keyLoadError = local.keyLoadError,
        local = local,
    )
}

private fun buildLoadedEditorState(
    providerId: String,
    draftId: String,
    catalog: ProviderCatalog,
    provider: ModelProvider,
    auth: ProviderAuthState,
    local: ProviderEditorLocal,
): ProviderEditorUiState {
    if (provider.methods.isEmpty()) return unavailableEditorState(draftId, local)
    return buildReadyEditorState(providerId, draftId, catalog, provider, auth, local)
}

private fun buildEditorState(
    providerId: String,
    draftId: String,
    source: ProviderState,
    auth: ProviderAuthState,
    local: ProviderEditorLocal,
): ProviderEditorUiState {
    val catalog = source.catalog()
    val provider = findProvider(catalog, providerId)
    if (local.loading) return ProviderEditorUiState.Loading(draftId, provider, local)
    if (catalog == null || provider == null) return unavailableEditorState(draftId, local)
    return buildLoadedEditorState(providerId, draftId, catalog, provider, auth, local)
}

private fun findInteractiveApiKeyMethod(methods: List<ProviderMethod>): ProviderMethod? {
    for (method in methods) {
        if (method.id == "api_key" && method.interactive) return method
    }
    return null
}

private fun resolvePreviewKeyMethodId(provider: ModelProvider?, connected: Boolean): String? {
    if (provider == null || connected) return null
    return findInteractiveApiKeyMethod(provider.methods)?.id
}

private fun unavailableProviderError(provider: ModelProvider?): UiText? =
    if (provider == null || provider.methods.isEmpty()) UiText.Resource(R.string.providers_dialog_setup_unavailable) else null

private fun isDraftConnected(catalog: ProviderCatalog?, draftId: String): Boolean =
    catalog != null && catalog.connectedDraftId == draftId

private fun applyInitialLoadResult(
    current: ProviderEditorLocal,
    provider: ModelProvider?,
    prompt: Result<AuthPrompt?, UiText>,
): ProviderEditorLocal {
    val unavailableError = unavailableProviderError(provider)
    return when (prompt) {
        is Result.Success -> current.copy(
            loading = false,
            error = unavailableError,
            initialKeyPrompt = prompt.value,
            keyLoadError = null,
        )
        is Result.Failure -> current.copy(
            loading = false,
            error = unavailableError,
            initialKeyPrompt = null,
            keyLoadError = prompt.error,
        )
    }
}

class ProviderEditorViewModel(
    private val session: ProviderModelsClient,
    private val authentication: ProviderAuthentication,
    savedState: SavedStateHandle,
) : ViewModel() {
    private val providerId = savedState.get<String>("provider")!!
    private val draftId = savedState.get<String>("draft-id") ?: UUID.randomUUID().toString().also { savedState["draft-id"] = it }
    private val keyGate = Mutex()

    private val stateful: Stateful<ProviderEditorUiState> = stateful(
        scope = viewModelScope,
        initial = buildEditorState(providerId, draftId, session.state.value, authentication.state.value, ProviderEditorLocal()),
        reduce = { (source, auth) -> buildEditorState(providerId, draftId, source, auth, local) },
        combined = combine(session.state, authentication.state, ::Pair),
    )
    val state: StateFlow<ProviderEditorUiState> = stateful.state

    init {
        viewModelScope.launch { loadInitialState() }
    }

    private suspend fun loadInitialKeyPrompt(
        provider: ModelProvider?,
        connected: Boolean,
    ): Result<AuthPrompt?, UiText> {
        val methodId = resolvePreviewKeyMethodId(provider, connected) ?: return Result.Success(null)
        return authentication.previewPrompt(providerId, methodId)
    }

    private suspend fun loadInitialState() {
        session.load().handleFailure { error ->
            val uiError = error.takeIf(String::isNotBlank)?.let(UiText::Literal)
                ?: UiText.Resource(R.string.provider_selection_error_load)
            updateLocal { it.copy(loading = false, error = uiError) }
            return
        }
        val catalog = session.state.value.catalog()
        val provider = findProvider(catalog, providerId)
        val prompt = loadInitialKeyPrompt(provider, isDraftConnected(catalog, draftId))
        updateLocal { applyInitialLoadResult(it, provider, prompt) }
    }

    private fun updateLocal(transform: (ProviderEditorLocal) -> ProviderEditorLocal) {
        val source = session.state.value
        val auth = authentication.state.value
        stateful.update { buildEditorState(providerId, draftId, source, auth, transform(local)) }
    }

    suspend fun connectApiKey(methodId: String, prepared: PreparedAuthAnswer? = null): Result<Unit, UiText> {
        val token = UUID.randomUUID().toString()
        updateLocal { current ->
            if (current.loading || current.connectingKeyToken != null) current
            else current.copy(connectingKey = true, connectingKeyToken = token, error = null, keyLoadError = null)
        }
        if (state.value.local.connectingKeyToken != token) return Result.Success(Unit)
        return try {
            keyGate.withLock {
                val result = captureResult({ it.message?.let(UiText::Literal) ?: UiText.Resource(R.string.provider_auth_failed) }) {
                    authentication.signIn(providerId, methodId, draftId, prepared).fold(
                        onSuccess = { Result.Success(it) },
                        onFailure = { Result.Failure(UiText.Literal(it)) },
                    )
                }.flatMap { it }
                currentCoroutineContext().ensureActive()
                if (result is Result.Failure) updateLocal { it.copy(error = result.error) }
                result
            }
        } finally {
            updateLocal {
                if (it.connectingKeyToken == token) it.copy(connectingKey = false, connectingKeyToken = null) else it
            }
        }
    }

    fun respond(answer: String): Result<Unit, String> = authentication.respond(answer)

    fun choose(optionId: String): Result<Unit, String> = authentication.choose(optionId)

    suspend fun save(draftConnected: Boolean, shouldSetDefault: Boolean): Result<Unit, UiText> {
        val saved = if (draftConnected) {
            keyGate.withLock { session.saveProvider(draftId) }
        } else {
            discard(draftConnected = false)
        }
        saved.handleFailure { error ->
            val uiError = UiText.Literal(error)
            updateLocal { it.copy(error = uiError) }
            return Result.Failure(uiError)
        }
        if (shouldSetDefault) {
            session.selectProviderDefault(providerId).handleFailure { error ->
                updateLocal { it.copy(error = error) }
                return Result.Failure(error)
            }
        }
        updateLocal { it.copy(error = null) }
        return Result.Success(Unit)
    }

    suspend fun discard(draftConnected: Boolean): Result<Unit, String> {
        if (!draftConnected && !state.value.local.connectingKey) return Result.Success(Unit)
        val result = session.discardProvider(draftId)
        if (result is Result.Failure) updateLocal { it.copy(error = UiText.Literal(result.error)) }
        return result
    }
}
