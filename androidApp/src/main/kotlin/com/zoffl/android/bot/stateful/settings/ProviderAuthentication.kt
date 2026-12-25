package com.zoffl.android.bot.stateful.settings

import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.ProviderAuthLinkMode
import com.zoffl.android.bot.gateway.settings.ProviderAuthUpdate
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.fold
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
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
}

private fun projectAuthPrompt(prompt: AuthPromptInternals): ActiveAuthPrompt = ActiveAuthPrompt(
    id = prompt.id,
    prompt = prompt.prompt,
    submitting = prompt.submitting,
    error = prompt.error,
)

private fun projectAuthState(coord: ProviderCoordinatorState, current: AuthInternals): ProviderAuthState = when (coord) {
    ProviderCoordinatorState.Closed -> ProviderAuthState.Closed
    is ProviderCoordinatorState.Active -> projectActiveCoordinatorAuth(coord.connected, current)
}

private fun projectActiveCoordinatorAuth(connected: Boolean, current: AuthInternals): ProviderAuthState = when (current) {
    AuthInternals.Idle, is AuthInternals.Previewing -> ProviderAuthState.Idle
    is AuthInternals.Active -> ProviderAuthState.Active(
        sessionToken = current.sessionToken,
        activePrompt = if (connected) current.activePrompt?.let(::projectAuthPrompt) else null,
        message = current.message,
        url = current.url,
        linkMode = current.linkMode,
        userCode = current.userCode,
    )
}

@OptIn(ExperimentalUuidApi::class)
class ProviderAuthentication(
    private val coordinator: ProviderSessionCoordinator,
    dispatchers: AppDispatchers,
) {
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private inner class DerivedProviderAuthStateFlow : StateFlow<ProviderAuthState> {
        override val value: ProviderAuthState
            get() = projectAuthState(coordinator.state.value, internals.value)

        override val replayCache: List<ProviderAuthState>
            get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<ProviderAuthState>): Nothing {
            combine(coordinator.state, internals, ::projectAuthState)
                .distinctUntilChanged()
                .collect(collector)
            awaitCancellation()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val internals = MutableStateFlow<AuthInternals>(AuthInternals.Idle)
    val state: StateFlow<ProviderAuthState> = DerivedProviderAuthStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.state.first { it is ProviderCoordinatorState.Closed }
            internals.update { AuthInternals.Idle }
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
            applyPromptToInternals(current, sessionToken, event, submitToken)
        }
        deliverPreparedAnswerIfMatched(previous, sessionToken, event, submitToken)
    }

    private fun applyPromptToInternals(
        current: AuthInternals,
        sessionToken: String,
        event: ProviderAuthUpdate.Prompt,
        submitToken: String,
    ): AuthInternals = when (current) {
        is AuthInternals.Previewing -> applyPromptToPreviewing(current, sessionToken, event)
        is AuthInternals.Active -> applyPromptToActiveIfMatching(current, sessionToken, event, submitToken)
        AuthInternals.Idle -> current
    }

    private fun applyPromptToPreviewing(
        current: AuthInternals.Previewing,
        sessionToken: String,
        event: ProviderAuthUpdate.Prompt,
    ): AuthInternals.Previewing = if (current.sessionToken == sessionToken) current.copy(prompt = event.value) else current

    private fun applyPromptToActiveIfMatching(
        current: AuthInternals.Active,
        sessionToken: String,
        event: ProviderAuthUpdate.Prompt,
        submitToken: String,
    ): AuthInternals.Active = if (current.sessionToken == sessionToken) applyPromptToActive(current, event, submitToken) else current

    private fun applyPromptToActive(
        current: AuthInternals.Active,
        event: ProviderAuthUpdate.Prompt,
        submitToken: String,
    ): AuthInternals.Active {
        val matched = current.preparedAnswer?.prompt == event.value
        return current.copy(
            activePrompt = AuthPromptInternals(
                id = event.promptId,
                prompt = event.value,
                submitting = matched,
                submitToken = submitToken.takeIf { matched },
                submitProgressRevision = current.progressRevision,
            ),
            preparedAnswer = null,
        )
    }

    private fun deliverPreparedAnswerIfMatched(
        previous: AuthInternals,
        sessionToken: String,
        event: ProviderAuthUpdate.Prompt,
        submitToken: String,
    ) {
        val prepared = matchingPreparedAnswer(previous, sessionToken, event.value) ?: return
        deliverAnswer(prepared.answer, sessionToken, event.promptId, submitToken)
    }

    private fun matchingPreparedAnswer(
        previous: AuthInternals,
        sessionToken: String,
        prompt: AuthPrompt,
    ): PreparedAuthAnswer? {
        val active = previous as? AuthInternals.Active ?: return null
        if (active.sessionToken != sessionToken) return null
        return active.preparedAnswer?.takeIf { it.prompt == prompt }
    }

    private fun handlePromptClosed(sessionToken: String, promptId: String) {
        internals.update { current ->
            if (current is AuthInternals.Active && matchesActivePrompt(current, sessionToken, promptId)) {
                current.copy(activePrompt = null)
            } else {
                current
            }
        }
    }

    private fun matchesActivePrompt(current: AuthInternals.Active, sessionToken: String, promptId: String): Boolean =
        current.sessionToken == sessionToken && current.activePrompt?.id == promptId

    private fun handleProgressEvent(sessionToken: String, event: ProviderAuthUpdate.Progress) {
        internals.update { current -> applyProgressUpdate(current, sessionToken, event) }
    }

    private fun applyProgressUpdate(
        current: AuthInternals,
        sessionToken: String,
        event: ProviderAuthUpdate.Progress,
    ): AuthInternals {
        if (current !is AuthInternals.Active || current.sessionToken != sessionToken) return current
        return mergeProgressUpdate(current, event)
    }

    private fun mergeProgressUpdate(current: AuthInternals.Active, event: ProviderAuthUpdate.Progress): AuthInternals.Active =
        current.copy(
            message = event.message?.let(UiText::Literal),
            url = event.url ?: current.url,
            linkMode = event.linkMode ?: current.linkMode,
            userCode = event.userCode ?: current.userCode,
            progressRevision = current.progressRevision + 1L,
        )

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
        if (isCoordinatorClosed()) return Result.Failure("Provider settings are closed.")
        val after = internals.updateAndGet { current -> if (current is AuthInternals.Idle) next else current }
        return resolveSlotOutcome(after, next)
    }

    private fun isCoordinatorClosed(): Boolean = coordinator.state.value is ProviderCoordinatorState.Closed

    private fun resolveSlotOutcome(after: AuthInternals, next: AuthInternals): Result<Unit, String> {
        val closed = isCoordinatorClosed()
        if (after === next) return resolveClaimedSlot(next, closed)
        return Result.Failure(if (closed) "Provider settings are closed." else "Authentication is already running.")
    }

    private fun resolveClaimedSlot(next: AuthInternals, closed: Boolean): Result<Unit, String> {
        if (!closed) return Result.Success(Unit)
        clearClaimedSlot(next)
        return Result.Failure("Provider settings are closed.")
    }

    private fun clearClaimedSlot(next: AuthInternals) {
        internals.update { if (it === next) AuthInternals.Idle else it }
    }

    private fun releaseSlot(token: String) {
        internals.update { current ->
            if (sessionTokenOf(current) == token) AuthInternals.Idle else current
        }
    }

    private fun sessionTokenOf(current: AuthInternals): String? = when (current) {
        is AuthInternals.Active -> current.sessionToken
        is AuthInternals.Previewing -> current.sessionToken
        AuthInternals.Idle -> null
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

    fun respond(answer: String, sessionToken: String? = null): Result<Unit, String> =
        submitAnswer(answer, sessionToken, select = false)

    fun choose(optionId: String, sessionToken: String? = null): Result<Unit, String> =
        submitAnswer(optionId, sessionToken, select = true)

    private fun submitAnswer(answer: String, sessionToken: String?, select: Boolean): Result<Unit, String> {
        if (!isCoordinatorConnected()) return Result.Success(Unit)
        val submitToken = Uuid.random().toString()
        val after = internals.updateAndGet { current ->
            beginSubmission(current, answer, sessionToken, submitToken, select)
        }
        val target = activeSubmissionTarget(after, submitToken) ?: return Result.Success(Unit)
        return deliverAnswer(answer, target.first, target.second, submitToken)
    }

    private fun isCoordinatorConnected(): Boolean =
        (coordinator.state.value as? ProviderCoordinatorState.Active)?.connected == true

    private fun activeSubmissionTarget(after: AuthInternals, submitToken: String): Pair<String, String>? {
        val active = after as? AuthInternals.Active ?: return null
        val promptId = matchingPendingPromptId(active.activePrompt, submitToken) ?: return null
        return active.sessionToken to promptId
    }

    private fun matchingPendingPromptId(prompt: AuthPromptInternals?, submitToken: String): String? =
        prompt?.takeIf { isPendingSubmitToken(it, submitToken) }?.id

    private fun isPendingSubmitToken(prompt: AuthPromptInternals, submitToken: String): Boolean =
        prompt.submitting && prompt.submitToken == submitToken

    private fun beginSubmission(
        current: AuthInternals,
        answer: String,
        sessionToken: String?,
        submitToken: String,
        select: Boolean,
    ): AuthInternals {
        val active = activeSessionMatching(current, sessionToken) ?: return current
        val activePrompt = active.activePrompt ?: return current
        if (!canSubmitPrompt(activePrompt, answer, select)) return current
        return active.copy(
            activePrompt = activePrompt.copy(
                submitting = true,
                submitToken = submitToken,
                submitProgressRevision = active.progressRevision,
                error = null,
            ),
        )
    }

    private fun activeSessionMatching(current: AuthInternals, sessionToken: String?): AuthInternals.Active? {
        val active = current as? AuthInternals.Active ?: return null
        return active.takeIf { matchesOptionalSession(it, sessionToken) }
    }

    private fun matchesOptionalSession(active: AuthInternals.Active, sessionToken: String?): Boolean {
        if (sessionToken == null) return true
        return active.sessionToken == sessionToken
    }

    private fun canSubmitPrompt(activePrompt: AuthPromptInternals, answer: String, select: Boolean): Boolean =
        !activePrompt.submitting && matchesSubmissionPrompt(activePrompt.prompt, answer, select)

    private fun matchesSubmissionPrompt(prompt: AuthPrompt, answer: String, select: Boolean): Boolean =
        if (select) prompt is AuthPrompt.Select && prompt.options.any { it.id == answer }
        else prompt is AuthPrompt.Input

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
        val active = current as? AuthInternals.Active ?: return current
        val activePrompt = matchingDeliveringPrompt(active, sessionToken, promptId, submitToken) ?: return current
        return applyDeliveryOutcome(active, activePrompt, sent)
    }

    private fun matchingDeliveringPrompt(
        active: AuthInternals.Active,
        sessionToken: String,
        promptId: String,
        submitToken: String,
    ): AuthPromptInternals? {
        if (active.sessionToken != sessionToken) return null
        return active.activePrompt?.takeIf { isExpectedDeliveringPrompt(it, promptId, submitToken) }
    }

    private fun isExpectedDeliveringPrompt(prompt: AuthPromptInternals, promptId: String, submitToken: String): Boolean =
        prompt.submitting && prompt.id == promptId && prompt.submitToken == submitToken

    private fun applyDeliveryOutcome(
        active: AuthInternals.Active,
        activePrompt: AuthPromptInternals,
        sent: Result<Unit, String>,
    ): AuthInternals.Active = when (sent) {
        is Result.Success -> active.copy(
            activePrompt = null,
            message = if (active.progressRevision == activePrompt.submitProgressRevision) {
                UiText.Resource(R.string.provider_auth_submitting_response)
            } else {
                active.message
            },
        )
        is Result.Failure -> active.copy(
            activePrompt = activePrompt.copy(submitting = false, submitToken = null, error = sent.error),
        )
    }
}
