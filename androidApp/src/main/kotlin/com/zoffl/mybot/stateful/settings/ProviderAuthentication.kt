package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ProviderAuthUpdate
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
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
        val message: String? = null,
        val url: String? = null,
        val eventType: String? = null,
        val userCode: String? = null,
        val preparedAnswer: PreparedAuthAnswer? = null,
        val sessionToken: String? = null,
        val submitToken: String? = null,
    ) : ProviderAuthState
    data object Closed : ProviderAuthState
}

private fun reduceAuthState(current: ProviderAuthState, coord: ProviderCoordinatorState): ProviderAuthState = when {
    !coord.available -> ProviderAuthState.Closed
    !coord.connected && current is ProviderAuthState.Active -> current.copy(prompt = null, submitting = false, preparedAnswer = null)
    else -> current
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
            coordinator.authEvents.collect { event ->
                when (event) {
                    is ProviderAuthUpdate.Prompt -> {
                        val current = state.value
                        val prepared = (current as? ProviderAuthState.Active)?.preparedAnswer
                        val matched = prepared != null && prepared.prompt == event.value
                        stateful.update {
                            if (this !is ProviderAuthState.Active) this
                            else copy(prompt = event.value, submitting = matched, error = null, preparedAnswer = null)
                        }
                        if (current is ProviderAuthState.Active && matched) {
                            deliverAnswer(prepared.answer)
                        }
                    }
                    ProviderAuthUpdate.PromptClosed -> stateful.update {
                        if (this is ProviderAuthState.Active) copy(prompt = null, submitting = false) else this
                    }
                    is ProviderAuthUpdate.Progress -> stateful.update {
                        if (this !is ProviderAuthState.Active) this
                        else copy(
                            message = event.message,
                            url = event.url ?: url,
                            eventType = event.type?.takeIf { it == "auth_url" || it == "device_code" } ?: eventType,
                            userCode = event.userCode ?: userCode,
                        )
                    }
                }
            }
        }
    }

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

    suspend fun previewPrompt(provider: String, method: String): Result<AuthPrompt?, String> = coroutineScope {
        val previewId = Uuid.random().toString()
        val previewToken = Uuid.random().toString()
        val outcomes = Channel<Result<AuthPrompt?, String>>(2)
        val prompt = launch(start = CoroutineStart.UNDISPATCHED) {
            val next = state.mapNotNull { current ->
                (current as? ProviderAuthState.Active)?.takeIf { it.sessionToken == previewToken }?.prompt
            }.first()
            outcomes.trySend(Result.Success(next))
        }
        val attempt = launch {
            val result = captureResult({ it.message ?: "Could not load API key setup." }) {
                runSignIn(provider, method, previewId, null, previewToken)
            }.flatMap { it }
            outcomes.trySend(result.map { null })
        }
        val cleanup: Result<Unit, String>
        val prepared: Result<AuthPrompt?, String> = try {
            outcomes.receive()
        } finally {
            prompt.cancel()
            outcomes.close()
            cleanup = withContext(NonCancellable) {
                attempt.cancelAndJoin()
                coordinator.discardProvider(previewId).map { }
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
        stateful.update {
            val currentPrompt = (this as? ProviderAuthState.Active)?.prompt
            if (this is ProviderAuthState.Active && currentPrompt != null && !submitting &&
                currentPrompt.type == "select" && currentPrompt.options.any { it.id == optionId }
            ) {
                copy(submitting = true, submitToken = token)
            } else {
                this
            }
        }
        val after = state.value
        if (after !is ProviderAuthState.Active || !after.submitting || after.submitToken != token) return Result.Success(Unit)
        return deliverAnswer(optionId)
    }

    private fun deliverAnswer(answer: String): Result<Unit, String> {
        val sent = coordinator.answerAuthentication(answer)
        stateful.update {
            if (this !is ProviderAuthState.Active || !submitting) this
            else copy(
                submitting = false,
                prompt = if (sent is Result.Success) null else prompt,
                message = if (sent is Result.Success) "Submitting response..." else message,
                error = (sent as? Result.Failure)?.error,
            )
        }
        return sent
    }
}
