package com.zoffl.mybot.stateful.settings

import android.util.Log
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ProviderAuthUpdate
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.map
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineDispatcher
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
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
    ioDispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val mutableState = MutableStateFlow<ProviderAuthState>(ProviderAuthState.Idle)
    val state: StateFlow<ProviderAuthState> = mutableState.asStateFlow()

    @Volatile private var preparedAnswer: PreparedAuthAnswer? = null

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.state.collect { coord ->
                if (!coord.available) {
                    preparedAnswer = null
                    mutableState.update { ProviderAuthState.Closed }
                    scope.cancel()
                } else if (!coord.connected) {
                    preparedAnswer = null
                    mutableState.update { current ->
                        if (current is ProviderAuthState.Active) current.copy(prompt = null, submitting = false) else current
                    }
                }
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.authEvents.collect { update ->
                when (update) {
                    is ProviderAuthUpdate.Prompt -> {
                        val prepared = preparedAnswer
                        val matched = prepared != null && prepared.prompt == update.value
                        if (prepared != null) preparedAnswer = null
                        val previous = mutableState.getAndUpdate { current ->
                            if (current !is ProviderAuthState.Active) current
                            else current.copy(prompt = update.value, submitting = matched, error = null)
                        }
                        if (previous is ProviderAuthState.Active && matched) {
                            deliverAnswer(prepared.answer)
                        }
                    }
                    ProviderAuthUpdate.PromptClosed -> mutableState.update { current ->
                        if (current is ProviderAuthState.Active) current.copy(prompt = null, submitting = false) else current
                    }
                    is ProviderAuthUpdate.Progress -> mutableState.update { current ->
                        if (current !is ProviderAuthState.Active) current
                        else current.copy(
                            message = update.message,
                            url = update.url ?: current.url,
                            eventType = update.type?.takeIf { it == "auth_url" || it == "device_code" } ?: current.eventType,
                            userCode = update.userCode ?: current.userCode,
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
        val previous = mutableState.getAndUpdate { current ->
            if (current is ProviderAuthState.Idle) ProviderAuthState.Active() else current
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
            mutableState.update { current -> if (current is ProviderAuthState.Active) ProviderAuthState.Idle else current }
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
        val previous = mutableState.getAndUpdate { current ->
            if (current is ProviderAuthState.Active && current.prompt != null && !current.submitting) {
                current.copy(submitting = true)
            } else current
        }
        if (previous !is ProviderAuthState.Active || previous.prompt == null || previous.submitting) return Result.Success(Unit)
        return deliverAnswer(answer)
    }

    fun choose(optionId: String): Result<Unit, String> {
        val previous = mutableState.getAndUpdate { current ->
            val prompt = (current as? ProviderAuthState.Active)?.prompt
            if (current is ProviderAuthState.Active && prompt != null && !current.submitting &&
                prompt.type == "select" && prompt.options.any { it.id == optionId }
            ) {
                current.copy(submitting = true)
            } else current
        }
        val prompt = (previous as? ProviderAuthState.Active)?.prompt
        if (previous !is ProviderAuthState.Active || prompt == null || previous.submitting ||
            prompt.type != "select" || prompt.options.none { it.id == optionId }
        ) return Result.Success(Unit)
        return deliverAnswer(optionId)
    }

    private fun deliverAnswer(answer: String): Result<Unit, String> {
        val sent = coordinator.answerAuthentication(answer)
        mutableState.update { current ->
            if (current !is ProviderAuthState.Active || !current.submitting) current
            else current.copy(
                submitting = false,
                prompt = if (sent is Result.Success) null else current.prompt,
                message = if (sent is Result.Success) "Submitting response..." else current.message,
                error = (sent as? Result.Failure)?.error,
            )
        }
        return sent
    }
}
