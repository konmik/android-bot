package com.zoffl.mybot.stateful.settings

import android.util.Log
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ProviderAuthLinkMode
import com.zoffl.mybot.gateway.settings.ProviderAuthUpdate
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.fold
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PreparedAuthAnswer(val prompt: AuthPrompt, val answer: String)

data class ActiveAuthPrompt(
    val id: String,
    val prompt: AuthPrompt,
    val submitting: Boolean = false,
    val error: String? = null,
)

sealed interface ProviderAuthState {
    data object Idle : ProviderAuthState
    data class Active(
        val sessionToken: String,
        val activePrompt: ActiveAuthPrompt? = null,
        val message: UiText? = null,
        val url: String? = null,
        val linkMode: ProviderAuthLinkMode? = null,
        val userCode: String? = null,
    ) : ProviderAuthState
    data object Closed : ProviderAuthState
}

private data class AuthPromptInternals(
    val id: String,
    val prompt: AuthPrompt,
    val submitting: Boolean = false,
    val error: String? = null,
    val submitToken: String? = null,
    val submitProgressRevision: Long = 0L,
)

private sealed interface AuthInternals {
    data object Idle : AuthInternals
    data class Previewing(
        val sessionToken: String,
        val prompt: AuthPrompt? = null,
    ) : AuthInternals
    data class Active(
        val sessionToken: String,
        val activePrompt: AuthPromptInternals? = null,
        val message: UiText? = null,
        val url: String? = null,
        val linkMode: ProviderAuthLinkMode? = null,
        val userCode: String? = null,
        val preparedAnswer: PreparedAuthAnswer? = null,
        val progressRevision: Long = 0L,
    ) : AuthInternals
    data object Closed : AuthInternals
}

private fun projectAuthPrompt(prompt: AuthPromptInternals): ActiveAuthPrompt = ActiveAuthPrompt(
    id = prompt.id,
    prompt = prompt.prompt,
    submitting = prompt.submitting,
    error = prompt.error,
)

private fun projectAuthState(coord: ProviderCoordinatorState, current: AuthInternals): ProviderAuthState = when (coord) {
    ProviderCoordinatorState.Closed -> ProviderAuthState.Closed
    is ProviderCoordinatorState.Active -> when (current) {
        AuthInternals.Idle, is AuthInternals.Previewing -> ProviderAuthState.Idle
        AuthInternals.Closed -> ProviderAuthState.Closed
        is AuthInternals.Active -> ProviderAuthState.Active(
            sessionToken = current.sessionToken,
            activePrompt = if (coord.connected) current.activePrompt?.let(::projectAuthPrompt) else null,
            message = current.message,
            url = current.url,
            linkMode = current.linkMode,
            userCode = current.userCode,
        )
    }
}

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class DerivedProviderAuthStateFlow(
    private val coordinatorState: StateFlow<ProviderCoordinatorState>,
    private val localState: StateFlow<AuthInternals>,
) : StateFlow<ProviderAuthState> {
    override val value: ProviderAuthState
        get() = projectAuthState(coordinatorState.value, localState.value)

    override val replayCache: List<ProviderAuthState>
        get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<ProviderAuthState>): Nothing {
        combine(coordinatorState, localState, ::projectAuthState)
            .distinctUntilChanged()
            .collect(collector)
        awaitCancellation()
    }
}

@OptIn(ExperimentalUuidApi::class)
class ProviderAuthentication(
    private val coordinator: ProviderSessionCoordinator,
    dispatchers: AppDispatchers,
) {
    private val exceptionHandler = CoroutineExceptionHandler { _, error ->
        Log.e("ProviderAuthentication", "Unexpected provider authentication failure.", error)
    }
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io + exceptionHandler)
    private val internals = MutableStateFlow<AuthInternals>(
        if (coordinator.state.value is ProviderCoordinatorState.Closed) AuthInternals.Closed else AuthInternals.Idle,
    )
    val state: StateFlow<ProviderAuthState> = DerivedProviderAuthStateFlow(coordinator.state, internals)

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.state.first { it is ProviderCoordinatorState.Closed }
            internals.update { AuthInternals.Closed }
            scope.cancel()
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.authEvents.collect { event -> handleAuthEvent(event) }
        }
    }

    private fun handleAuthEvent(event: ProviderAuthEvent) {
        when (val update = event.update) {
            is ProviderAuthUpdate.Prompt -> handlePromptEvent(event.sessionToken, update)
            is ProviderAuthUpdate.PromptClosed -> handlePromptClosed(event.sessionToken, update.promptId)
            is ProviderAuthUpdate.Progress -> handleProgressEvent(event.sessionToken, update)
        }
    }

    private fun handlePromptEvent(sessionToken: String, event: ProviderAuthUpdate.Prompt) {
        val submitToken = Uuid.random().toString()
        val previous = internals.getAndUpdate { current ->
            when {
                current is AuthInternals.Previewing && current.sessionToken == sessionToken ->
                    current.copy(prompt = event.value)
                current is AuthInternals.Active && current.sessionToken == sessionToken -> {
                    val matched = current.preparedAnswer?.prompt == event.value
                    current.copy(
                        activePrompt = AuthPromptInternals(
                            id = event.promptId,
                            prompt = event.value,
                            submitting = matched,
                            submitToken = if (matched) submitToken else null,
                            submitProgressRevision = current.progressRevision,
                        ),
                        preparedAnswer = null,
                    )
                }
                else -> current
            }
        }
        val active = previous as? AuthInternals.Active ?: return
        if (active.sessionToken != sessionToken) return
        val prepared = active.preparedAnswer ?: return
        if (prepared.prompt == event.value) {
            deliverAnswer(prepared.answer, active.sessionToken, event.promptId, submitToken)
        }
    }

    private fun handlePromptClosed(sessionToken: String, promptId: String) {
        internals.update { current ->
            if (current is AuthInternals.Active && current.sessionToken == sessionToken && current.activePrompt?.id == promptId) {
                current.copy(activePrompt = null)
            } else {
                current
            }
        }
    }

    private fun handleProgressEvent(sessionToken: String, event: ProviderAuthUpdate.Progress) {
        internals.update { current -> applyProgressUpdate(current, sessionToken, event) }
    }

    private fun applyProgressUpdate(
        current: AuthInternals,
        sessionToken: String,
        event: ProviderAuthUpdate.Progress,
    ): AuthInternals {
        if (current !is AuthInternals.Active || current.sessionToken != sessionToken) return current
        return current.copy(
            message = event.message?.let(UiText::Literal),
            url = event.url ?: current.url,
            linkMode = event.linkMode ?: current.linkMode,
            userCode = event.userCode ?: current.userCode,
            progressRevision = current.progressRevision + 1L,
        )
    }

    suspend fun signIn(
        provider: String,
        method: String,
        draftId: String? = null,
        prepared: PreparedAuthAnswer? = null,
        sessionToken: String = Uuid.random().toString(),
    ): Result<Unit, String> {
        acquireSlot(AuthInternals.Active(sessionToken = sessionToken, preparedAnswer = prepared)).handleFailure {
            return Result.Failure(it)
        }
        return try {
            coordinator.login(provider, method, draftId, sessionToken).map { }
        } finally {
            releaseSlot(sessionToken)
        }
    }

    private suspend fun acquireSlot(next: AuthInternals): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        if (coordinator.state.value is ProviderCoordinatorState.Closed) {
            return Result.Failure("Provider settings are closed.")
        }
        val after = internals.updateAndGet { current ->
            if (current is AuthInternals.Idle) next else current
        }
        if (after === next && coordinator.state.value is ProviderCoordinatorState.Closed) {
            internals.update { AuthInternals.Closed }
            return Result.Failure("Provider settings are closed.")
        }
        return when {
            after === next -> Result.Success(Unit)
            after is AuthInternals.Closed || coordinator.state.value is ProviderCoordinatorState.Closed ->
                Result.Failure("Provider settings are closed.")
            else -> Result.Failure("Authentication is already running.")
        }
    }

    private fun releaseSlot(token: String) {
        internals.update { current ->
            when {
                current is AuthInternals.Active && current.sessionToken == token -> AuthInternals.Idle
                current is AuthInternals.Previewing && current.sessionToken == token -> AuthInternals.Idle
                else -> current
            }
        }
    }

    suspend fun previewPrompt(provider: String, method: String): Result<AuthPrompt?, UiText> {
        val previewId = Uuid.random().toString()
        val previewToken = Uuid.random().toString()
        acquireSlot(AuthInternals.Previewing(sessionToken = previewToken)).handleFailure { error ->
            return Result.Failure(UiText.Literal(error))
        }
        var cleanup: Result<Unit, UiText> = Result.Success(Unit)
        return try {
            val prepared: Result<AuthPrompt?, UiText> = coroutineScope {
                val outcomes = Channel<Result<AuthPrompt?, UiText>>(2)
                var loginStarted = false
                val prompt = launch(start = CoroutineStart.UNDISPATCHED) {
                    val next = internals.mapNotNull { current ->
                        (current as? AuthInternals.Previewing)?.takeIf { it.sessionToken == previewToken }?.prompt
                    }.first()
                    outcomes.trySend(Result.Success(next))
                }
                val attempt = launch {
                    loginStarted = true
                    val result = captureResult({ it.message?.let(UiText::Literal) ?: UiText.Resource(R.string.provider_editor_error_load_key_setup) }) {
                        coordinator.login(provider, method, previewId, previewToken).fold(
                            onSuccess = { Result.Success(Unit) },
                            onFailure = { Result.Failure(UiText.Literal(it)) },
                        )
                    }.flatMap { it }
                    outcomes.trySend(result.map { null })
                }
                try {
                    outcomes.receive()
                } finally {
                    prompt.cancel()
                    outcomes.close()
                    withContext(NonCancellable) {
                        attempt.cancelAndJoin()
                        val coord = coordinator.state.value
                        if (loginStarted && coord is ProviderCoordinatorState.Active && coord.connected) {
                            cleanup = coordinator.discardProvider(previewId).fold(
                                onSuccess = { Result.Success(Unit) },
                                onFailure = { Result.Failure(UiText.Literal(it)) },
                            )
                        }
                    }
                }
            }
            prepared.flatMap { value -> cleanup.map { value } }
        } finally {
            releaseSlot(previewToken)
        }
    }

    fun respond(answer: String, sessionToken: String? = null): Result<Unit, String> {
        val coord = coordinator.state.value as? ProviderCoordinatorState.Active ?: return Result.Success(Unit)
        if (!coord.connected) return Result.Success(Unit)
        val submitToken = Uuid.random().toString()
        val after = internals.updateAndGet { current -> beginInputSubmission(current, sessionToken, submitToken) }
        val active = after as? AuthInternals.Active ?: return Result.Success(Unit)
        val activePrompt = active.activePrompt ?: return Result.Success(Unit)
        if (!activePrompt.submitting || activePrompt.submitToken != submitToken) return Result.Success(Unit)
        return deliverAnswer(answer, active.sessionToken, activePrompt.id, submitToken)
    }

    fun choose(optionId: String, sessionToken: String? = null): Result<Unit, String> {
        val coord = coordinator.state.value as? ProviderCoordinatorState.Active ?: return Result.Success(Unit)
        if (!coord.connected) return Result.Success(Unit)
        val submitToken = Uuid.random().toString()
        val after = internals.updateAndGet { current -> beginSelectSubmission(current, optionId, sessionToken, submitToken) }
        val active = after as? AuthInternals.Active ?: return Result.Success(Unit)
        val activePrompt = active.activePrompt ?: return Result.Success(Unit)
        if (!activePrompt.submitting || activePrompt.submitToken != submitToken) return Result.Success(Unit)
        return deliverAnswer(optionId, active.sessionToken, activePrompt.id, submitToken)
    }

    private fun beginInputSubmission(
        current: AuthInternals,
        sessionToken: String?,
        submitToken: String,
    ): AuthInternals {
        if (current !is AuthInternals.Active || (sessionToken != null && current.sessionToken != sessionToken)) return current
        val activePrompt = current.activePrompt ?: return current
        if (activePrompt.submitting || activePrompt.prompt !is AuthPrompt.Input) return current
        return current.copy(
            activePrompt = activePrompt.copy(
                submitting = true,
                submitToken = submitToken,
                submitProgressRevision = current.progressRevision,
                error = null,
            ),
        )
    }

    private fun beginSelectSubmission(
        current: AuthInternals,
        optionId: String,
        sessionToken: String?,
        submitToken: String,
    ): AuthInternals {
        if (current !is AuthInternals.Active || (sessionToken != null && current.sessionToken != sessionToken)) return current
        val activePrompt = current.activePrompt ?: return current
        if (activePrompt.submitting) return current
        val select = activePrompt.prompt as? AuthPrompt.Select ?: return current
        if (select.options.none { it.id == optionId }) return current
        return current.copy(
            activePrompt = activePrompt.copy(
                submitting = true,
                submitToken = submitToken,
                submitProgressRevision = current.progressRevision,
                error = null,
            ),
        )
    }

    private fun deliverAnswer(answer: String, sessionToken: String, promptId: String, submitToken: String): Result<Unit, String> {
        val sent = coordinator.answerAuthentication(answer, sessionToken, promptId)
        internals.update { current -> applyAnswerDelivery(current, sessionToken, promptId, submitToken, sent) }
        return sent
    }

    private fun applyAnswerDelivery(
        current: AuthInternals,
        sessionToken: String,
        promptId: String,
        submitToken: String,
        sent: Result<Unit, String>,
    ): AuthInternals {
        if (current !is AuthInternals.Active || current.sessionToken != sessionToken) return current
        val activePrompt = current.activePrompt ?: return current
        if (!activePrompt.submitting || activePrompt.id != promptId || activePrompt.submitToken != submitToken) return current
        return when (sent) {
            is Result.Success -> current.copy(
                activePrompt = null,
                message = if (current.progressRevision == activePrompt.submitProgressRevision) {
                    UiText.Resource(R.string.provider_auth_submitting_response)
                } else {
                    current.message
                },
            )
            is Result.Failure -> current.copy(
                activePrompt = activePrompt.copy(submitting = false, submitToken = null, error = sent.error),
            )
        }
    }
}
