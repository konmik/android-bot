package com.zoffl.android.bot.stateful.settings

import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.ProviderAuthLinkMode
import com.zoffl.android.bot.gateway.settings.ProviderAuthUpdate
import com.zoffl.android.bot.gateway.settings.ProviderHostEvent
import com.zoffl.android.bot.gateway.settings.ProviderHostGateway
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.fold
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class PreparedAuthAnswer(val prompt: AuthPrompt, val answer: String)

data class ActiveAuthPrompt(
    val id: String,
    val prompt: AuthPrompt,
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

private data class SubmissionTarget(
    val sessionToken: String,
    val promptId: String,
    val previousMessage: UiText?,
)

private fun reconcileAuthWithCoordinator(
    current: ProviderAuthState,
    coord: ProviderCoordinatorState,
): ProviderAuthState = when (coord) {
    ProviderCoordinatorState.Closed -> ProviderAuthState.Closed
    is ProviderCoordinatorState.Active ->
        if (!coord.connected && current is ProviderAuthState.Active) current.copy(activePrompt = null) else current
}

private fun applyAuthUpdate(
    current: ProviderAuthState,
    event: ProviderHostEvent.Auth,
): ProviderAuthState {
    val active = current as? ProviderAuthState.Active ?: return current
    if (active.sessionToken != event.requestId) return current
    return when (val update = event.update) {
        is ProviderAuthUpdate.Prompt -> active.copy(activePrompt = ActiveAuthPrompt(update.promptId, update.value))
        is ProviderAuthUpdate.PromptClosed -> closeMatchingPrompt(active, update.promptId)
        is ProviderAuthUpdate.Progress -> applyProgressToActive(active, update)
    }
}

private fun closeMatchingPrompt(active: ProviderAuthState.Active, promptId: String): ProviderAuthState.Active =
    if (active.activePrompt?.id == promptId) active.copy(activePrompt = null) else active

private fun applyProgressToActive(
    active: ProviderAuthState.Active,
    update: ProviderAuthUpdate.Progress,
): ProviderAuthState.Active = active.copy(
    message = update.message?.let(UiText::Literal),
    url = update.url ?: active.url,
    linkMode = update.linkMode ?: active.linkMode,
    userCode = update.userCode ?: active.userCode,
)

private fun validateActiveSubmission(
    active: ProviderAuthState.Active,
    answer: String,
    select: Boolean,
): Result<SubmissionTarget, String> {
    val activePrompt = active.activePrompt ?: return Result.Failure("No active authentication prompt.")
    if (!matchesSubmissionPrompt(activePrompt.prompt, answer, select)) {
        return Result.Failure("Invalid authentication response.")
    }
    return Result.Success(SubmissionTarget(active.sessionToken, activePrompt.id, active.message))
}

private fun matchesSessionToken(active: ProviderAuthState.Active, sessionToken: String?): Boolean =
    sessionToken == null || active.sessionToken == sessionToken

private fun validateSubmission(
    current: ProviderAuthState,
    sessionToken: String?,
    answer: String,
    select: Boolean,
): Result<SubmissionTarget, String> {
    if (current !is ProviderAuthState.Active) return Result.Failure("No active authentication session.")
    if (!matchesSessionToken(current, sessionToken)) {
        return Result.Failure("Authentication session does not match.")
    }
    return validateActiveSubmission(current, answer, select)
}

private fun matchesSubmissionPrompt(prompt: AuthPrompt, answer: String, select: Boolean): Boolean =
    if (select) prompt is AuthPrompt.Select && prompt.options.any { it.id == answer }
    else prompt is AuthPrompt.Input

private fun matchingActiveAuth(
    current: ProviderAuthState,
    sessionToken: String,
): ProviderAuthState.Active? {
    if (current !is ProviderAuthState.Active) return null
    return if (current.sessionToken == sessionToken) current else null
}

private fun matchingActivePrompt(
    active: ProviderAuthState.Active,
    promptId: String,
): ActiveAuthPrompt? = active.activePrompt?.takeIf { it.id == promptId }

private fun clearErrorOnPrompt(
    active: ProviderAuthState.Active,
    prompt: ActiveAuthPrompt,
): ProviderAuthState.Active =
    if (prompt.error == null) active else active.copy(activePrompt = prompt.copy(error = null))

private fun clearPromptError(
    current: ProviderAuthState,
    target: SubmissionTarget,
): ProviderAuthState {
    val active = matchingActiveAuth(current, target.sessionToken) ?: return current
    val prompt = matchingActivePrompt(active, target.promptId) ?: return current
    return clearErrorOnPrompt(active, prompt)
}

private fun applyDeliveryOutcome(
    current: ProviderAuthState,
    target: SubmissionTarget,
    sent: Result<Unit, String>,
): ProviderAuthState {
    val active = matchingActiveAuth(current, target.sessionToken) ?: return current
    val prompt = matchingActivePrompt(active, target.promptId) ?: return current
    return updateDeliveredPrompt(active, prompt, target.previousMessage, sent)
}

private fun clearMatchingAuthSession(
    current: ProviderAuthState,
    sessionToken: String,
): ProviderAuthState = if (matchingActiveAuth(current, sessionToken) != null) ProviderAuthState.Idle else current

private fun updateDeliveredPrompt(
    active: ProviderAuthState.Active,
    prompt: ActiveAuthPrompt,
    previousMessage: UiText?,
    sent: Result<Unit, String>,
): ProviderAuthState.Active = when (sent) {
    is Result.Success -> active.copy(
        activePrompt = null,
        message = if (active.message == previousMessage) {
            UiText.Resource(R.string.provider_auth_submitting_response)
        } else {
            active.message
        },
    )
    is Result.Failure -> active.copy(
        activePrompt = prompt.copy(error = sent.error),
    )
}

private fun previewPromptFromUpdate(update: ProviderAuthUpdate): Result<AuthPrompt?, UiText>? {
    if (update !is ProviderAuthUpdate.Prompt) return null
    return Result.Success(update.value)
}

private fun previewPromptFromEvent(
    event: ProviderHostEvent,
    previewToken: String,
): Result<AuthPrompt?, UiText>? {
    if (event !is ProviderHostEvent.Auth) return null
    if (event.requestId != previewToken) return null
    return previewPromptFromUpdate(event.update)
}

private fun previewClosedFromCoordinator(coord: ProviderCoordinatorState): Result<AuthPrompt?, UiText>? =
    if (coord is ProviderCoordinatorState.Closed) {
        Result.Failure(UiText.Literal("Provider settings are closed."))
    } else {
        null
    }

class ProviderAuthentication(
    private val coordinator: ProviderSessionCoordinator,
    private val host: ProviderHostGateway,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private val slotLock = Any()
    private var previewing = false
    private var submittingPrompt: Pair<String, String>? = null
    private val mutableState = MutableStateFlow(
        reconcileAuthWithCoordinator(ProviderAuthState.Idle, coordinator.state.value),
    )
    val state: StateFlow<ProviderAuthState> = mutableState.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.state.collect(::handleCoordinatorState)
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            host.events.collect { event ->
                if (event is ProviderHostEvent.Auth) {
                    mutableState.update { current -> applyAuthUpdate(current, event) }
                }
            }
        }
    }

    private fun handleCoordinatorState(coord: ProviderCoordinatorState) {
        val next = synchronized(slotLock) {
            mutableState.updateAndGet { current -> reconcileAuthWithCoordinator(current, coord) }
        }
        if (next is ProviderAuthState.Closed) scope.cancel()
    }

    suspend fun signIn(
        provider: String,
        method: String,
        draftId: String? = null,
        prepared: PreparedAuthAnswer? = null,
        sessionToken: String = Uuid.random().toString(),
    ): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        claimAuthSlot(sessionToken).handleFailure { return Result.Failure(it) }
        return try {
            if (prepared == null) {
                coordinator.login(provider, method, draftId, sessionToken).map { }
            } else {
                signInWithPreparedAnswer(provider, method, draftId, prepared, sessionToken)
            }
        } finally {
            releaseActiveSlot(sessionToken)
        }
    }

    private suspend fun signInWithPreparedAnswer(
        provider: String,
        method: String,
        draftId: String?,
        prepared: PreparedAuthAnswer,
        sessionToken: String,
    ): Result<Unit, String> = coroutineScope {
        val preparedJob = launch(start = CoroutineStart.UNDISPATCHED) {
            autoSubmitPreparedPrompt(sessionToken, prepared)
        }
        try {
            coordinator.login(provider, method, draftId, sessionToken).map { }
        } finally {
            preparedJob.cancel()
        }
    }

    private suspend fun autoSubmitPreparedPrompt(sessionToken: String, prepared: PreparedAuthAnswer) {
        val firstPrompt = state.mapNotNull { current ->
            val active = current as? ProviderAuthState.Active ?: return@mapNotNull null
            if (active.sessionToken == sessionToken) active.activePrompt else null
        }.first()
        if (firstPrompt.prompt == prepared.prompt) {
            submitAnswer(prepared.answer, sessionToken, firstPrompt.prompt is AuthPrompt.Select).handleFailure { }
        }
    }

    private fun claimAuthSlot(sessionToken: String?): Result<Unit, String> = synchronized(slotLock) {
        val current = reconcileAuthWithCoordinator(mutableState.value, coordinator.state.value)
        mutableState.value = current
        when {
            current is ProviderAuthState.Closed -> Result.Failure("Provider settings are closed.")
            previewing || current is ProviderAuthState.Active -> Result.Failure("Authentication is already running.")
            else -> {
                if (sessionToken != null) mutableState.value = ProviderAuthState.Active(sessionToken = sessionToken)
                else previewing = true
                Result.Success(Unit)
            }
        }
    }

    private fun clearSubmittingPrompt(sessionToken: String) {
        val current = submittingPrompt ?: return
        clearSubmittingPromptIfMatches(current, sessionToken)
    }

    private fun clearSubmittingPromptIfMatches(current: Pair<String, String>, sessionToken: String) {
        if (current.first == sessionToken) submittingPrompt = null
    }

    private fun releaseActiveSlot(sessionToken: String) {
        synchronized(slotLock) {
            clearSubmittingPrompt(sessionToken)
            mutableState.update { current -> clearMatchingAuthSession(current, sessionToken) }
        }
    }

    suspend fun previewPrompt(provider: String, method: String): Result<AuthPrompt?, UiText> {
        currentCoroutineContext().ensureActive()
        claimAuthSlot(sessionToken = null).handleFailure { return Result.Failure(UiText.Literal(it)) }
        return try {
            runPreviewPrompt(provider, method, Uuid.random().toString(), Uuid.random().toString())
        } finally {
            synchronized(slotLock) { previewing = false }
        }
    }

    private suspend fun runPreviewPrompt(
        provider: String,
        method: String,
        previewId: String,
        previewToken: String,
    ): Result<AuthPrompt?, UiText> = coroutineScope {
        val outcomes = Channel<Result<AuthPrompt?, UiText>>(capacity = 4)
        val eventCollector = launch(start = CoroutineStart.UNDISPATCHED) {
            host.events.collect { event ->
                previewPromptFromEvent(event, previewToken)?.let { outcomes.trySend(it).let { } }
            }
        }
        val closeCollector = launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.state.collect { coord ->
                previewClosedFromCoordinator(coord)?.let { outcomes.trySend(it).let { } }
            }
        }
        val loginJob = launch(start = CoroutineStart.LAZY) {
            outcomes.trySend(executePreviewLogin(provider, method, previewId, previewToken)).let { }
        }
        loginJob.start()
        try {
            outcomes.receive()
        } finally {
            eventCollector.cancel()
            closeCollector.cancel()
            outcomes.close()
            cleanupPreviewLogin(loginJob, previewId)
        }
    }

    private suspend fun executePreviewLogin(
        provider: String,
        method: String,
        previewId: String,
        previewToken: String,
    ): Result<AuthPrompt?, UiText> = captureResult({ previewErrorText(it) }) {
        coordinator.login(provider, method, previewId, previewToken).fold(
            onSuccess = { Result.Success(null) },
            onFailure = { Result.Failure(UiText.Literal(it)) },
        )
    }.flatMap { it }

    private fun previewErrorText(error: Exception): UiText =
        error.message?.let(UiText::Literal) ?: UiText.Resource(R.string.provider_editor_error_load_key_setup)

    private suspend fun cleanupPreviewLogin(loginJob: Job, previewId: String) {
        withContext(NonCancellable) {
            withTimeoutOrNull(3.seconds) { loginJob.cancelAndJoin() }
            withTimeoutOrNull(5.seconds) {
                captureResult("Discard preview provider.") {
                    coordinator.discardProviderIfConnected(previewId)
                }.flatMap { it }.handleFailure { }
            }
        }
    }

    fun respond(answer: String, sessionToken: String? = null): Result<Unit, String> =
        submitAnswer(answer, sessionToken, select = false)

    fun choose(optionId: String, sessionToken: String? = null): Result<Unit, String> =
        submitAnswer(optionId, sessionToken, select = true)

    private fun submitAnswer(answer: String, sessionToken: String?, select: Boolean): Result<Unit, String> {
        val coord = coordinator.state.value
        if (coord !is ProviderCoordinatorState.Active || !coord.connected) return Result.Failure("Provider settings stopped.")
        val target = claimSubmissionTarget(sessionToken, answer, select)
            .fold(onSuccess = { it }, onFailure = { return Result.Failure(it) })
        return deliverAndFinishSubmission(answer, target)
    }

    private fun claimSubmissionTarget(
        sessionToken: String?,
        answer: String,
        select: Boolean,
    ): Result<SubmissionTarget, String> = synchronized(slotLock) {
        val target = validateSubmission(mutableState.value, sessionToken, answer, select)
            .fold(onSuccess = { it }, onFailure = { return@synchronized Result.Failure(it) })
        val key = target.sessionToken to target.promptId
        if (submittingPrompt == key) {
            return@synchronized Result.Failure("Authentication response is already being submitted.")
        }
        submittingPrompt = key
        mutableState.update { clearPromptError(it, target) }
        Result.Success(target)
    }

    private fun deliverAndFinishSubmission(answer: String, target: SubmissionTarget): Result<Unit, String> {
        var outcome: Result<Unit, String>? = null
        return try {
            val sent = captureResult({ it.message ?: "Provider settings stopped." }) {
                host.answerAuthentication(answer, target.sessionToken, target.promptId)
            }.flatMap { it }
            outcome = sent
            sent
        } finally {
            val finalResult = outcome ?: Result.Failure("Provider settings stopped.")
            finishSubmission(target, finalResult)
        }
    }

    private fun finishSubmission(target: SubmissionTarget, finalResult: Result<Unit, String>) {
        synchronized(slotLock) {
            if (submittingPrompt == (target.sessionToken to target.promptId)) {
                submittingPrompt = null
            }
            mutableState.update { current -> applyDeliveryOutcome(current, target, finalResult) }
        }
    }
}
