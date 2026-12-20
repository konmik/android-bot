package com.zoffl.mybot.ui.settings.providereditor

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.stateful.settings.PreparedAuthAnswer
import com.zoffl.mybot.stateful.settings.ProviderAuthState
import com.zoffl.mybot.stateful.settings.ProviderAuthentication
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.availableDefaultModel
import com.zoffl.mybot.stateful.settings.catalog
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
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
    val error: String? = null,
    val initialKeyPrompt: AuthPrompt? = null,
    val keyLoadError: String? = null,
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
        val error: String? = null,
        val keyLoadError: String? = null,
        val local: ProviderEditorLocal = ProviderEditorLocal(),
    ) : ProviderEditorUiState

    data class Unavailable(
        val draftId: String,
        val error: String,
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

private fun buildEditorState(
    providerId: String,
    draftId: String,
    source: ProviderState,
    auth: ProviderAuthState,
    local: ProviderEditorLocal,
): ProviderEditorUiState {
    val catalog = source.catalog()
    val provider = catalog?.providers?.firstOrNull { it.id == providerId }
    if (local.loading) return ProviderEditorUiState.Loading(draftId, provider, local)
    if (provider == null || provider.methods.isEmpty()) {
        return ProviderEditorUiState.Unavailable(draftId, local.error ?: "This provider setup is no longer available.", local)
    }
    val connected = catalog.connectedDraftId == draftId
    val defaultProvider = catalog.availableDefaultModel()?.provider
    val first = defaultProvider == null && catalog.providers.none { it.configured && it.id != providerId }
    val currentDefault = defaultProvider == providerId
    val activeAuth = auth as? ProviderAuthState.Active
    val keyPrompt = when {
        connected -> ProviderKeyPrompt.Idle
        local.connectingKey -> {
            val active = activeAuth?.prompt?.takeIf { !activeAuth.submitting }
            if (active != null) ProviderKeyPrompt.Active(active) else ProviderKeyPrompt.Waiting
        }
        local.initialKeyPrompt != null -> ProviderKeyPrompt.Prepared(local.initialKeyPrompt)
        else -> ProviderKeyPrompt.Idle
    }
    return ProviderEditorUiState.Ready(
        draftId = draftId,
        provider = provider,
        firstProvider = first,
        currentDefault = currentDefault,
        draftConnected = connected,
        keyPrompt = keyPrompt,
        error = (if (local.connectingKey) activeAuth?.error else null) ?: local.error,
        keyLoadError = local.keyLoadError,
        local = local,
    )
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
        viewModelScope.launch {
            session.load().handleFailure { error ->
                updateLocal { it.copy(loading = false, error = error) }
                return@launch
            }
            val catalog = session.state.value.catalog()
            val provider = catalog?.providers?.firstOrNull { it.id == providerId }
            val connected = catalog?.connectedDraftId == draftId
            val keyMethod = provider?.methods?.firstOrNull { it.id == "api_key" && it.interactive }
            val prompt = if (keyMethod != null && !connected) {
                authentication.previewPrompt(providerId, keyMethod.id)
            } else Result.Success(null)
            updateLocal {
                it.copy(
                    loading = false,
                    error = if (provider == null || provider.methods.isEmpty()) "This provider setup is no longer available." else null,
                    initialKeyPrompt = (prompt as? Result.Success)?.value,
                    keyLoadError = (prompt as? Result.Failure)?.error,
                )
            }
        }
    }

    private fun updateLocal(transform: (ProviderEditorLocal) -> ProviderEditorLocal) {
        val source = session.state.value
        val auth = authentication.state.value
        stateful.update { buildEditorState(providerId, draftId, source, auth, transform(local)) }
    }

    suspend fun connectApiKey(methodId: String, prepared: PreparedAuthAnswer? = null): Result<Unit, String> {
        val token = UUID.randomUUID().toString()
        updateLocal { current ->
            if (current.loading || current.connectingKeyToken != null) current
            else current.copy(connectingKey = true, connectingKeyToken = token, error = null, keyLoadError = null)
        }
        if (state.value.local.connectingKeyToken != token) return Result.Success(Unit)
        return try {
            keyGate.withLock {
                val result = captureResult({ it.message ?: "Sign-in failed." }) {
                    authentication.signIn(providerId, methodId, draftId, prepared)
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

    suspend fun save(draftConnected: Boolean, shouldSetDefault: Boolean): Result<Unit, String> {
        val saved = if (draftConnected) {
            keyGate.withLock { session.saveProvider(draftId) }
        } else {
            discard(draftConnected = false)
        }
        saved.handleFailure { error ->
            updateLocal { it.copy(error = error) }
            return Result.Failure(error)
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
        if (result is Result.Failure) updateLocal { it.copy(error = result.error) }
        return result
    }
}
