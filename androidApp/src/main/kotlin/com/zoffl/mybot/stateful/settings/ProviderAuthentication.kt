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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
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
    ) : ProviderAuthState
    data object Closed : ProviderAuthState
}

@OptIn(ExperimentalUuidApi::class)
class ProviderAuthentication(
    private val coordinator: ProviderSessionCoordinator,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val stateful: Stateful<ProviderAuthState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = ProviderAuthState.Idle,
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<ProviderAuthState> = stateful.state

    @Volatile private var preparedAnswer: PreparedAuthAnswer? = null

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.state.collect { coord ->
                if (!coord.available) {
                    preparedAnswer = null
                    stateful.update { ProviderAuthState.Closed }
                    scope.cancel()
                } else if (!coord.connected) {
                    preparedAnswer = null
                    stateful.update {
                        if (this is ProviderAuthState.Active) copy(prompt = null, submitting = false) else this
                    }
                }
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.authEvents.collect { event ->
                when (event) {
                    is ProviderAuthUpdate.Prompt -> {
                        val prepared = preparedAnswer
                        val matched = prepared != null && prepared.prompt == event.value
                        if (prepared != null) preparedAnswer = null
                        var wasActive = false
                        stateful.update {
                            wasActive = this is ProviderAuthState.Active
                            if (this !is ProviderAuthState.Active) this
                            else copy(prompt = event.value, submitting = matched, error = null)
                        }
                        if (wasActive && matched) {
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
    ): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        var previous: ProviderAuthState = ProviderAuthState.Idle
        stateful.update {
            previous = this
            if (this is ProviderAuthState.Idle) ProviderAuthState.Active() else this
        }
        when (previous) {
            ProviderAuthState.Closed -> return Result.Failure("Provider settings are closed.")
            is ProviderAuthState.Active -> return Result.Failure("Authentication is already running.")
            ProviderAuthState.Idle -> Unit
        }
        preparedAnswer = prepared
        return try {
            coordinator.login(provider, method, draftId).map { }
        } finally {
            preparedAnswer = null
            stateful.update { if (this is ProviderAuthState.Active) ProviderAuthState.Idle else this }
        }
    }

    suspend fun previewPrompt(provider: String, method: String): Result<AuthPrompt?, String> = coroutineScope {
        val previewId = Uuid.random().toString()
        val prompt = async(start = CoroutineStart.UNDISPATCHED) {
            coordinator.authEvents.filterIsInstance<ProviderAuthUpdate.Prompt>().first().value
        }
        val attempt = async {
            captureResult({ it.message ?: "Could not load API key setup." }) {
                signIn(provider, method, previewId)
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
                coordinator.discardProvider(previewId).map { }
            }
        }
        prepared.flatMap { value -> cleanup.map { value } }
    }

    fun respond(answer: String): Result<Unit, String> {
        var accepted = false
        stateful.update {
            if (this is ProviderAuthState.Active && prompt != null && !submitting) {
                accepted = true
                copy(submitting = true)
            } else {
                accepted = false
                this
            }
        }
        if (!accepted) return Result.Success(Unit)
        return deliverAnswer(answer)
    }

    fun choose(optionId: String): Result<Unit, String> {
        var accepted = false
        stateful.update {
            val currentPrompt = (this as? ProviderAuthState.Active)?.prompt
            if (this is ProviderAuthState.Active && currentPrompt != null && !submitting &&
                currentPrompt.type == "select" && currentPrompt.options.any { it.id == optionId }
            ) {
                accepted = true
                copy(submitting = true)
            } else {
                accepted = false
                this
            }
        }
        if (!accepted) return Result.Success(Unit)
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
