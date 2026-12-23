package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ProviderAuthUpdate
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.fold
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.stateful
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PreparedAuthAnswer(val prompt: AuthPrompt, val answer: String)

sealed interface ProviderAuthState {
    data object Idle : ProviderAuthState
    data class Active(
        val prompt: AuthPrompt? = null,
        val submitting: Boolean = false,
        val error: String? = null,
        val message: UiText? = null,
        val url: String? = null,
        val eventType: String? = null,
        val userCode: String? = null,
        val preparedAnswer: PreparedAuthAnswer? = null,
        val sessionToken: String? = null,
        val submitToken: String? = null,
    ) : ProviderAuthState
    data object Closed : ProviderAuthState
}

private fun reduceAuthState(current: ProviderAuthState, coord: ProviderCoordinatorState): ProviderAuthState = when (coord) {
    ProviderCoordinatorState.Closed -> ProviderAuthState.Closed
    is ProviderCoordinatorState.Active ->
        if (!coord.connected && current is ProviderAuthState.Active) {
            current.copy(prompt = null, submitting = false, preparedAnswer = null)
        } else {
            current
        }
}

@OptIn(ExperimentalUuidApi::class)
class ProviderAuthentication(
    private val coordinator: ProviderSessionCoordinator,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val stateScope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private val stateful: Stateful<ProviderAuthState> = stateful(
        scope = stateScope,
        initial = reduceAuthState(ProviderAuthState.Idle, coordinator.state.value),
        reduce = { coord -> reduceAuthState(this, coord) },
        combined = coordinator.state,
    )
    val state: StateFlow<ProviderAuthState> = stateful.state

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            state.first { it is ProviderAuthState.Closed }
            scope.cancel()
            stateScope.cancel()
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.authEvents.collect { event -> handleAuthEvent(event) }
        }
    }

    private fun handleAuthEvent(event: ProviderAuthUpdate) {
        when (event) {
            is ProviderAuthUpdate.Prompt -> handlePromptEvent(event)
            ProviderAuthUpdate.PromptClosed -> handlePromptClosed()
            is ProviderAuthUpdate.Progress -> handleProgressEvent(event)
        }
    }

    private fun handlePromptEvent(event: ProviderAuthUpdate.Prompt) {
        val matchedAnswer = matchingPreparedAnswer(state.value, event.value)
        stateful.update { applyPromptUpdate(this, event.value, matchedAnswer != null) }
        if (matchedAnswer != null) deliverAnswer(matchedAnswer)
    }

    private fun matchingPreparedAnswer(current: ProviderAuthState, prompt: AuthPrompt): String? {
        if (current !is ProviderAuthState.Active) return null
        val prepared = current.preparedAnswer ?: return null
        return if (prepared.prompt == prompt) prepared.answer else null
    }

    private fun applyPromptUpdate(current: ProviderAuthState, prompt: AuthPrompt, matched: Boolean): ProviderAuthState =
        if (current !is ProviderAuthState.Active) current
        else current.copy(prompt = prompt, submitting = matched, error = null, preparedAnswer = null)

    private fun handlePromptClosed() {
        stateful.update { if (this is ProviderAuthState.Active) copy(prompt = null, submitting = false) else this }
    }

    private fun handleProgressEvent(event: ProviderAuthUpdate.Progress) {
        stateful.update { applyProgressUpdate(this, event) }
    }

    private fun applyProgressUpdate(current: ProviderAuthState, event: ProviderAuthUpdate.Progress): ProviderAuthState {
        if (current !is ProviderAuthState.Active) return current
        return current.copy(
            message = event.message?.let(UiText::Literal),
            url = event.url ?: current.url,
            eventType = resolveProgressEventType(event.type, current.eventType),
            userCode = event.userCode ?: current.userCode,
        )
    }

    private fun resolveProgressEventType(type: String?, existing: String?): String? =
        if (type == "auth_url" || type == "device_code") type else existing

    suspend fun signIn(
        provider: String,
        method: String,
        draftId: String? = null,
        prepared: PreparedAuthAnswer? = null,
    ): Result<Unit, String> = runSignIn(provider, method, draftId, prepared, Uuid.random().toString())

    private suspend fun runSignIn(
        provider: String,
        method: String,
        draftId: String?,
        prepared: PreparedAuthAnswer?,
        token: String,
    ): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        stateful.update {
            if (this is ProviderAuthState.Idle) ProviderAuthState.Active(preparedAnswer = prepared, sessionToken = token) else this
        }
        val current = state.value
        when {
            current is ProviderAuthState.Active && current.sessionToken == token -> Unit
            current is ProviderAuthState.Closed -> return Result.Failure("Provider settings are closed.")
            else -> return Result.Failure("Authentication is already running.")
        }
        return try {
            coordinator.login(provider, method, draftId).map { }
        } finally {
            stateful.update { if (this is ProviderAuthState.Active && sessionToken == token) ProviderAuthState.Idle else this }
        }
    }

    suspend fun previewPrompt(provider: String, method: String): Result<AuthPrompt?, UiText> = coroutineScope {
        val previewId = Uuid.random().toString()
        val previewToken = Uuid.random().toString()
        val outcomes = Channel<Result<AuthPrompt?, UiText>>(2)
        val prompt = launch(start = CoroutineStart.UNDISPATCHED) {
            val next = state.mapNotNull { current ->
                (current as? ProviderAuthState.Active)?.takeIf { it.sessionToken == previewToken }?.prompt
            }.first()
            outcomes.trySend(Result.Success(next))
        }
        val attempt = launch {
            val result = captureResult({ it.message?.let(UiText::Literal) ?: UiText.Resource(R.string.provider_editor_error_load_key_setup) }) {
                runSignIn(provider, method, previewId, null, previewToken).fold(
                    onSuccess = { Result.Success(it) },
                    onFailure = { Result.Failure(UiText.Literal(it)) },
                )
            }.flatMap { it }
            outcomes.trySend(result.map { null })
        }
        val cleanup: Result<Unit, UiText>
        val prepared: Result<AuthPrompt?, UiText> = try {
            outcomes.receive()
        } finally {
            prompt.cancel()
            outcomes.close()
            cleanup = withContext(NonCancellable) {
                attempt.cancelAndJoin()
                coordinator.discardProvider(previewId).fold(
                    onSuccess = { Result.Success(Unit) },
                    onFailure = { Result.Failure(UiText.Literal(it)) },
                )
            }
        }
        prepared.flatMap { value -> cleanup.map { value } }
    }

    fun respond(answer: String): Result<Unit, String> {
        val token = Uuid.random().toString()
        stateful.update {
            if (this is ProviderAuthState.Active && prompt != null && !submitting) {
                copy(submitting = true, submitToken = token)
            } else {
                this
            }
        }
        val after = state.value
        if (after !is ProviderAuthState.Active || !after.submitting || after.submitToken != token) return Result.Success(Unit)
        return deliverAnswer(answer)
    }

    fun choose(optionId: String): Result<Unit, String> {
        val token = Uuid.random().toString()
        stateful.update { beginSelectSubmission(this, optionId, token) }
        val after = state.value
        if (after !is ProviderAuthState.Active || !after.submitting || after.submitToken != token) return Result.Success(Unit)
        return deliverAnswer(optionId)
    }

    private fun beginSelectSubmission(current: ProviderAuthState, optionId: String, token: String): ProviderAuthState =
        if (current is ProviderAuthState.Active && canSelectOption(current, optionId)) {
            current.copy(submitting = true, submitToken = token)
        } else {
            current
        }

    private fun canSelectOption(active: ProviderAuthState.Active, optionId: String): Boolean {
        val prompt = active.prompt
        if (active.submitting || prompt == null) return false
        return matchesSelectOption(prompt, optionId)
    }

    private fun matchesSelectOption(prompt: AuthPrompt, optionId: String): Boolean =
        prompt.type == "select" && prompt.options.any { it.id == optionId }

    private fun deliverAnswer(answer: String): Result<Unit, String> {
        val sent = coordinator.answerAuthentication(answer)
        stateful.update { applyAnswerDelivery(this, sent) }
        return sent
    }

    private fun applyAnswerDelivery(current: ProviderAuthState, sent: Result<Unit, String>): ProviderAuthState {
        if (current !is ProviderAuthState.Active || !current.submitting) return current
        return finishSubmitting(current, sent)
    }

    private fun finishSubmitting(active: ProviderAuthState.Active, sent: Result<Unit, String>): ProviderAuthState = when (sent) {
        is Result.Success -> active.copy(submitting = false, prompt = null, message = UiText.Resource(R.string.provider_auth_submitting_response), error = null)
        is Result.Failure -> active.copy(submitting = false, error = sent.error)
    }
}
