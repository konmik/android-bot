package com.zoffl.mybot.ui.settings.providereditor

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.PreparedAuthAnswer
import com.zoffl.mybot.stateful.settings.ProviderAuthentication
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.availableDefaultModel
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.handleFailure
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface ProviderKeyPrompt {
    data object Idle : ProviderKeyPrompt
    data object Waiting : ProviderKeyPrompt
    data class Prepared(val prompt: AuthPrompt) : ProviderKeyPrompt
    data class Active(val prompt: AuthPrompt) : ProviderKeyPrompt
}

data class ProviderEditorUiState(
    val draftId: String = "",
    val provider: ModelProvider? = null,
    val loading: Boolean = true,
    val firstProvider: Boolean = false,
    val currentDefault: Boolean = false,
    val draftConnected: Boolean = false,
    val keyPrompt: ProviderKeyPrompt = ProviderKeyPrompt.Idle,
    val error: String? = null,
    val keyLoadError: String? = null,
)

private data class ProviderEditorLocalState(
    val loading: Boolean = true,
    val connectingKey: Boolean = false,
    val error: String? = null,
    val initialKeyPrompt: AuthPrompt? = null,
    val keyLoadError: String? = null,
)

private fun providerEditorUiState(
    providerId: String,
    draftId: String,
    source: ProviderState,
    auth: ProviderAuthState,
    local: ProviderEditorLocalState,
): ProviderEditorUiState {
    val catalog = when (source) {
        is Readiness.Ready -> source.state.catalog
        is Readiness.Partial -> source.state.catalog
        Readiness.Loading, Readiness.NotSetUp -> null
    }
    val provider = catalog?.providers?.firstOrNull { it.id == providerId }
    val connected = catalog?.connectedDraftId == draftId
    val defaultProvider = catalog?.availableDefaultModel()?.provider
    val first = defaultProvider == null && catalog?.providers?.none { it.configured && it.id != providerId } == true
    val currentDefault = defaultProvider == providerId
    val keyPrompt = when {
        connected -> ProviderKeyPrompt.Idle
        local.connectingKey -> {
            val active = auth.prompt?.takeIf { auth.running && auth.submission == null }
            if (active != null) ProviderKeyPrompt.Active(active) else ProviderKeyPrompt.Waiting
        }
        local.initialKeyPrompt != null -> ProviderKeyPrompt.Prepared(local.initialKeyPrompt)
        else -> ProviderKeyPrompt.Idle
    }
    return ProviderEditorUiState(
        draftId = draftId,
        provider = provider,
        loading = local.loading,
        firstProvider = first,
        currentDefault = currentDefault,
        draftConnected = connected,
        keyPrompt = keyPrompt,
        error = (if (local.connectingKey) auth.error else null) ?: local.error,
        keyLoadError = local.keyLoadError,
    )
}

class ProviderEditorViewModel(
    private val session: ProviderModelsClient,
    private val authentication: ProviderAuthentication,
    savedState: SavedStateHandle,
) : ViewModel() {
    private val providerId = savedState.get<String>("provider")!!
    private val draftId = savedState.get<String>("draft-id") ?: UUID.randomUUID().toString().also { savedState["draft-id"] = it }
    private val local = MutableStateFlow(ProviderEditorLocalState())
    private var keyJob: Job? = null
    val state: StateFlow<ProviderEditorUiState> = combine(session.state, authentication.state, local) { source, auth, own ->
        providerEditorUiState(providerId, draftId, source, auth, own)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, providerEditorUiState(providerId, draftId, session.state.value, authentication.state.value, local.value))

    init {
        viewModelScope.launch {
            session.load().handleFailure { error ->
                local.update { it.copy(loading = false, error = error) }
                return@launch
            }
            val loaded = current()
            val keyMethod = loaded.provider?.methods?.firstOrNull { it.id == "api_key" && it.interactive }
            val prompt = if (keyMethod != null && !loaded.draftConnected) {
                authentication.previewPrompt(providerId, keyMethod.id)
            } else Result.Success(null)
            local.update {
                it.copy(
                    loading = false,
                    error = if (loaded.provider == null || loaded.provider.methods.isEmpty()) "This provider setup is no longer available." else null,
                    initialKeyPrompt = (prompt as? Result.Success)?.value,
                    keyLoadError = (prompt as? Result.Failure)?.error,
                )
            }
        }
    }

    private fun current() = providerEditorUiState(providerId, draftId, session.state.value, authentication.state.value, local.value)

    suspend fun connectApiKey(prepared: PreparedAuthAnswer? = null): Result<Unit, String> {
        val snapshot = current()
        val method = snapshot.provider?.methods?.firstOrNull { it.id == "api_key" && it.interactive }
            ?: return Result.Failure("API key setup is unavailable.")
        if (snapshot.loading || snapshot.draftConnected || local.value.connectingKey) return Result.Success(Unit)
        val job = currentCoroutineContext()[Job]
        keyJob = job
        local.update { it.copy(connectingKey = true, error = null, keyLoadError = null) }
        return try {
            val result = captureResult({ it.message ?: "Sign-in failed." }) {
                authentication.signIn(providerId, method.id, draftId, prepared)
            }.flatMap { it }
            currentCoroutineContext().ensureActive()
            if (result is Result.Failure) local.update { it.copy(error = result.error) }
            result
        } finally {
            if (keyJob === job) keyJob = null
            local.update { it.copy(connectingKey = false) }
        }
    }

    fun respond(promptId: String, answer: String): Result<Unit, String> =
        if (local.value.connectingKey) authentication.respond(promptId, answer) else Result.Success(Unit)

    fun choose(promptId: String, optionId: String): Result<Unit, String> =
        if (local.value.connectingKey) authentication.choose(promptId, optionId) else Result.Success(Unit)

    suspend fun save(useAsDefault: Boolean): Result<Unit, String> {
        val snapshot = current()
        if (snapshot.loading) return Result.Failure("Provider setup is still loading.")
        val saved = if (snapshot.draftConnected) {
            keyJob?.join()
            session.saveProvider(draftId)
        } else {
            discard()
        }
        saved.handleFailure { error ->
            local.update { it.copy(error = error) }
            return Result.Failure(error)
        }
        val shouldSetDefault = snapshot.firstProvider || snapshot.currentDefault || useAsDefault
        if (shouldSetDefault) {
            session.selectProviderDefault(providerId).handleFailure { error ->
                local.update { it.copy(error = error) }
                return Result.Failure(error)
            }
        }
        local.update { it.copy(error = null) }
        return Result.Success(Unit)
    }

    suspend fun discard(): Result<Unit, String> {
        val pending = keyJob
        pending?.cancelAndJoin()
        if (pending == null && !current().draftConnected) return Result.Success(Unit)
        val result = session.discardProvider(draftId)
        if (result is Result.Failure) local.update { it.copy(error = result.error) }
        return result
    }
}
