package com.zoffl.mybot.ui.settings.providereditor

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderMethod
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderAuthentication
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.availableDefaultModel
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

enum class ProviderEditorPhase { Loading, Editing, Saving, Discarding, Completed }

sealed interface ProviderKeyInput {
    data object Idle : ProviderKeyInput
    data object Waiting : ProviderKeyInput
    data class Prompt(val request: AuthPrompt, val answer: String = "", val active: Boolean = false) : ProviderKeyInput
}

data class ProviderEditorUiState(
    val provider: ModelProvider? = null,
    val method: ProviderMethod? = null,
    val useAsDefault: Boolean = false,
    val firstProvider: Boolean = false,
    val currentDefault: Boolean = false,
    val phase: ProviderEditorPhase = ProviderEditorPhase.Loading,
    val error: String? = null,
    val discard: Boolean = false,
    val hasChanges: Boolean = false,
    val draftConnected: Boolean = false,
    val keyInput: ProviderKeyInput = ProviderKeyInput.Idle,
)

val ProviderEditorUiState.busy: Boolean
    get() = phase != ProviderEditorPhase.Editing

val ProviderEditorUiState.leaving: Boolean
    get() = phase == ProviderEditorPhase.Saving || phase == ProviderEditorPhase.Discarding || phase == ProviderEditorPhase.Completed

private val ProviderEditorUiState.connecting: Boolean
    get() = keyInput == ProviderKeyInput.Waiting || (keyInput as? ProviderKeyInput.Prompt)?.active == true

val ProviderEditorUiState.handlesBack: Boolean
    get() = leaving || hasChanges || connecting

val ProviderEditorUiState.canConnect: Boolean
    get() = !busy && method?.interactive == true && !draftConnected && when (val input = keyInput) {
        ProviderKeyInput.Idle -> true
        ProviderKeyInput.Waiting -> false
        is ProviderKeyInput.Prompt -> input.request.type != "select" && (input.request.type != "secret" || input.answer.isNotBlank())
    }

val ProviderEditorUiState.canSave: Boolean
    get() = !busy && method?.let {
        (it.interactive && draftConnected) || it.configured && when (val input = keyInput) {
            ProviderKeyInput.Idle -> true
            ProviderKeyInput.Waiting -> false
            is ProviderKeyInput.Prompt -> !input.active && input.answer.isEmpty()
        }
    } == true

val ProviderEditorUiState.selectable: Boolean
    get() = !busy && !firstProvider && !currentDefault

val ProviderEditorUiState.canChooseMethod: Boolean
    get() = !busy && !draftConnected && !connecting

private data class ProviderEditorEditState(
    val methodId: String?,
    val selected: Boolean = false,
    val phase: ProviderEditorPhase = ProviderEditorPhase.Loading,
    val error: String? = null,
    val discard: Boolean = false,
    val keyInput: ProviderKeyInput = ProviderKeyInput.Idle,
    val initialKeyPrompt: AuthPrompt? = null,
    val keyLoadError: String? = null,
)

class ProviderEditorViewModel(
    private val session: ProviderModelsClient,
    private val authentication: ProviderAuthentication,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private val providerId = savedState.get<String>("provider")!!
    private val draftId = savedState.get<String>("draft-id") ?: UUID.randomUUID().toString().also { savedState["draft-id"] = it }
    private val local = MutableStateFlow(ProviderEditorEditState(
        methodId = savedState.get<String>("authentication-method"),
        selected = savedState.get<Boolean>("use-as-default") == true,
    ))
    private var keyJob: Job? = null
    val state = combine(session.state, local, ::project)
        .stateIn(viewModelScope, SharingStarted.Eagerly, project(session.state.value, local.value))

    private fun project(source: ProviderState, edit: ProviderEditorEditState): ProviderEditorUiState {
        val catalog = when (source) {
            is Readiness.Ready -> source.state.catalog
            is Readiness.Partial -> source.state.catalog
            Readiness.Loading, Readiness.NotSetUp -> null
        }
        val provider = catalog?.providers?.firstOrNull { it.id == providerId }
        val connected = catalog?.connectedDraftId == draftId
        val methods = provider?.methods.orEmpty()
        val selectedMethod = methods.firstOrNull { it.id == edit.methodId }
        val method = selectedMethod ?: if (connected) null else {
            methods.firstOrNull { it.configured } ?: methods.firstOrNull { it.id == "oauth" } ?: methods.firstOrNull()
        }
        val defaultProvider = catalog?.availableDefaultModel()?.provider
        val first = defaultProvider == null && catalog?.providers?.none { it.configured && it.id != providerId } == true
        val currentDefault = defaultProvider == providerId
        val required = first || currentDefault
        val hasKey = (edit.keyInput as? ProviderKeyInput.Prompt)?.answer?.isNotEmpty() == true
        val apiKeySelected = method?.id == "api_key"
        return ProviderEditorUiState(
            provider, method,
            required || edit.selected, first, currentDefault, edit.phase,
            edit.error ?: edit.keyLoadError.takeIf { apiKeySelected }, edit.discard,
            hasChanges = connected || hasKey || !required && edit.selected, draftConnected = connected,
            keyInput = edit.keyInput.takeIf { apiKeySelected && !connected } ?: ProviderKeyInput.Idle,
        )
    }

    fun selectMethod(methodId: String) {
        val current = current()
        if (!current.canChooseMethod || current.method?.id == methodId ||
            current.provider?.methods?.none { it.id == methodId } != false) return
        savedState["authentication-method"] = methodId
        local.update { it.copy(methodId = methodId, error = null, keyInput = it.preparedKeyInput()) }
    }

    private fun current() = project(session.state.value, local.value)

    private fun useMethod(methodId: String) {
        savedState["authentication-method"] = methodId
        local.update { it.copy(methodId = methodId, error = null) }
    }

    init {
        viewModelScope.launch {
            session.load().handleFailure {
                local.value = local.value.copy(phase = ProviderEditorPhase.Editing, error = it)
                return@launch
            }
            val loaded = current()
            val keyMethod = loaded.provider?.methods?.firstOrNull { it.id == "api_key" && it.interactive }
            val prompt = if (keyMethod != null && !loaded.draftConnected) loadKeyPrompt(keyMethod.id) else Result.Success(null)
            local.update {
                val prepared = it.copy(
                    phase = ProviderEditorPhase.Editing,
                    error = if (loaded.provider == null || loaded.method == null) "This provider setup is no longer available." else null,
                    initialKeyPrompt = (prompt as? Result.Success)?.value,
                    keyLoadError = (prompt as? Result.Failure)?.error,
                )
                prepared.copy(keyInput = prepared.preparedKeyInput())
            }
        }
    }

    private suspend fun loadKeyPrompt(methodId: String): Result<AuthPrompt?, String> = coroutineScope {
        val previewId = UUID.randomUUID().toString()
        val prompt = async(start = CoroutineStart.UNDISPATCHED) {
            authentication.state.mapNotNull { auth -> if (auth.running) auth.prompt else null }.first()
        }
        val attempt = async {
            captureResult({ it.message ?: "Could not load API key setup." }) {
                authentication.signIn(providerId, methodId, previewId)
            }.flatMap { it }
        }
        val cleanup: Result<Unit, String>
        val prepared: Result<AuthPrompt?, String> = try {
            select {
                prompt.onAwait { Result.Success(it) }
                attempt.onAwait { it.map { null } }
            }
        } finally {
            prompt.cancel()
            cleanup = withContext(NonCancellable) {
                attempt.cancelAndJoin()
                session.discardProvider(previewId)
            }
        }
        cleanup.flatMap { prepared }
    }

    private fun ProviderEditorEditState.preparedKeyInput(): ProviderKeyInput =
        initialKeyPrompt?.let { ProviderKeyInput.Prompt(it) } ?: ProviderKeyInput.Idle

    fun selectDefault(value: Boolean) {
        if (!current().selectable) return
        savedState["use-as-default"] = value
        local.value = local.value.copy(selected = value, error = null)
    }

    fun save() {
        val current = current()
        if (!current.canSave) return
        local.value = local.value.copy(phase = ProviderEditorPhase.Saving, error = null)
        viewModelScope.launch {
            val saved = if (current.draftConnected) {
                keyJob?.join()
                session.saveProvider(draftId)
            } else stopConnection()
            saved.handleFailure {
                local.value = local.value.copy(phase = ProviderEditorPhase.Editing, error = it)
                return@launch
            }
            if (current.useAsDefault) session.selectProviderDefault(providerId).handleFailure {
                local.value = local.value.copy(phase = ProviderEditorPhase.Editing, error = it)
                return@launch
            }
            local.value = local.value.copy(phase = ProviderEditorPhase.Completed)
        }
    }

    fun connect(onConnect: (String, String) -> Unit) {
        val current = current()
        val method = current.method ?: return
        if (!current.canConnect) return
        if (method.id == "api_key") {
            if (current.keyInput == ProviderKeyInput.Idle) startKeyEntry()
        } else {
            useMethod(method.id)
            onConnect(method.id, draftId)
        }
    }

    fun editKeyAnswer(promptId: String, answer: String) {
        val current = current()
        if (current.busy || current.method?.id != "api_key") return
        local.update { edit ->
            val prompt = edit.keyInput as? ProviderKeyInput.Prompt ?: return@update edit
            if (prompt.request.id != promptId || prompt.request.type == "select") edit
            else edit.copy(keyInput = prompt.copy(answer = answer))
        }
    }

    fun submitKeyAnswer(promptId: String) {
        val current = current()
        val prompt = current.keyInput as? ProviderKeyInput.Prompt ?: return
        if (prompt.request.id == promptId && current.canConnect) sendKeyAnswer(prompt.request.id, prompt.answer)
    }

    fun chooseKeyAnswer(promptId: String, optionId: String) {
        val current = current()
        val prompt = (current.keyInput as? ProviderKeyInput.Prompt)?.request ?: return
        if (!current.busy && prompt.id == promptId && prompt.type == "select" && prompt.options.any { it.id == optionId }) {
            sendKeyAnswer(prompt.id, optionId)
        }
    }

    private fun sendKeyAnswer(promptId: String, answer: String) {
        val form = current().keyInput as? ProviderKeyInput.Prompt ?: return
        if (!form.active) {
            startKeyEntry(form.request, answer)
            return
        }
        local.update { it.copy(keyInput = ProviderKeyInput.Waiting, error = null) }
        authentication.respond(promptId, answer).handleFailure { error ->
            local.update { it.copy(error = error) }
        }
    }

    private fun startKeyEntry(preparedPrompt: AuthPrompt? = null, preparedAnswer: String = "") {
        val current = current()
        val method = current.method ?: return
        if (current.busy || !method.interactive || current.draftConnected || method.id != "api_key" || keyJob != null) return
        useMethod(method.id)
        local.update { it.copy(keyInput = ProviderKeyInput.Waiting, keyLoadError = null) }
        val attempt = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var firstPrompt = preparedPrompt
            val observation = launch(start = CoroutineStart.UNDISPATCHED) {
                authentication.state.collect { auth ->
                    auth.error?.let { error -> local.update { it.copy(error = error) } }
                    val prompt = auth.prompt
                    if (auth.running && prompt != null && auth.submission == null) {
                        val expected = firstPrompt
                        firstPrompt = null
                        if (expected?.copy(id = prompt.id) == prompt) {
                            authentication.respond(prompt.id, preparedAnswer).handleFailure { error ->
                                local.update { it.copy(error = error) }
                            }
                        } else {
                            local.update { edit ->
                                val previous = edit.keyInput as? ProviderKeyInput.Prompt
                                val answer = previous?.takeIf { it.request.id == prompt.id }?.answer.orEmpty()
                                edit.copy(keyInput = ProviderKeyInput.Prompt(prompt, answer, active = true))
                            }
                        }
                    }
                }
            }
            try {
                val result = authentication.signIn(providerId, method.id, draftId)
                currentCoroutineContext().ensureActive()
                result.handleFailure { error -> local.update { it.copy(error = error) } }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                local.update { it.copy(error = error.message ?: "Sign-in failed.") }
            } finally {
                observation.cancel()
                keyJob = null
                local.update { it.copy(keyInput = it.preparedKeyInput()) }
            }
        }
        keyJob = attempt
        attempt.start()
    }

    private suspend fun stopConnection(): Result<Unit, String> {
        val pending = keyJob
        pending?.cancelAndJoin()
        if (pending != null && keyJob === pending) {
            keyJob = null
            local.update { it.copy(keyInput = it.preparedKeyInput()) }
        }
        if (pending == null && !current().draftConnected) return Result.Success(Unit)
        return session.discardProvider(draftId)
    }

    fun requestBack(onBack: () -> Unit) {
        val current = current()
        if (current.leaving) return
        if (current.hasChanges) local.value = local.value.copy(discard = true) else discard(onBack)
    }

    fun discard(onBack: () -> Unit) {
        val current = current()
        if (current.leaving) return
        if (!current.draftConnected && keyJob == null) {
            onBack()
            return
        }
        local.value = local.value.copy(phase = ProviderEditorPhase.Discarding, discard = false, error = null)
        viewModelScope.launch {
            stopConnection().handleFailure {
                local.value = local.value.copy(phase = ProviderEditorPhase.Editing, error = it)
                return@launch
            }
            onBack()
        }
    }

    fun dismissDiscard() { local.value = local.value.copy(discard = false) }
}
