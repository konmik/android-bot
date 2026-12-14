package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderAuthUpdate
import com.zoffl.mybot.gateway.settings.ProviderGateway
import com.zoffl.mybot.gateway.settings.ProviderGatewayEvent
import com.zoffl.mybot.gateway.settings.ProviderOperation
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
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

data class PreparedAuthAnswer(val prompt: AuthPrompt, val answer: String)

fun ProviderAuthState.receive(event: ProviderAuthUpdate): ProviderAuthState = when (event) {
    is ProviderAuthUpdate.Prompt -> if (running) copy(prompt = event.value, submission = null, error = null) else this
    is ProviderAuthUpdate.PromptClosed -> if (prompt?.id == event.id) copy(prompt = null, submission = null) else this
    is ProviderAuthUpdate.Progress -> if (running) copy(
        message = event.message,
        url = event.url ?: url,
        eventType = event.type?.takeIf { it == "auth_url" || it == "device_code" } ?: eventType,
        userCode = event.userCode ?: userCode,
    ) else this
}

private data class ProviderAuthSession(
    val requestId: String? = null,
    val state: ProviderAuthState = ProviderAuthState(),
    val prepared: PreparedAuthAnswer? = null,
)

@OptIn(ExperimentalUuidApi::class)
class ProviderAuthentication(
    private val gateway: ProviderGateway,
    ioDispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val session = MutableStateFlow(ProviderAuthSession())
    val state: StateFlow<ProviderAuthState> = session.map { it.state }
        .stateIn(scope, SharingStarted.Eagerly, ProviderAuthState())

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            gateway.events.collect { event ->
                when (event) {
                    is ProviderGatewayEvent.LoginStarted -> session.update { current ->
                        if (current.requestId == event.requestId) current.copy(state = current.state.copy(running = true)) else current
                    }
                    is ProviderGatewayEvent.Authentication -> {
                        val autoSubmission = Uuid.random().toString()
                        val previous = session.getAndUpdate { current ->
                            if (current.requestId != event.requestId || !current.state.running) current
                            else if (event.update is ProviderAuthUpdate.Prompt && current.prepared != null) {
                                val incoming = event.update.value
                                val matched = current.prepared.prompt.copy(id = incoming.id) == incoming
                                current.copy(
                                    prepared = null,
                                    state = current.state.copy(
                                        prompt = incoming,
                                        submission = if (matched) autoSubmission else null,
                                        error = null,
                                    ),
                                )
                            } else {
                                current.copy(state = current.state.receive(event.update))
                            }
                        }
                        val prepared = previous.prepared
                        if (previous.requestId == event.requestId && previous.state.running &&
                            event.update is ProviderAuthUpdate.Prompt && prepared != null
                        ) {
                            val incoming = event.update.value
                            if (prepared.prompt.copy(id = incoming.id) == incoming) {
                                deliverAnswer(incoming.id, prepared.answer, autoSubmission)
                            }
                        }
                    }
                    is ProviderGatewayEvent.Disconnected -> session.update { current ->
                        if (current.requestId == null) current
                        else current.copy(prepared = null, state = current.state.copy(running = false, prompt = null))
                    }
                    is ProviderGatewayEvent.Work -> if (!event.available) {
                        session.value = ProviderAuthSession()
                        scope.launch {
                            state.first { it == ProviderAuthState() }
                            scope.cancel()
                        }
                    }
                    is ProviderGatewayEvent.Connected, is ProviderGatewayEvent.Catalog, is ProviderGatewayEvent.CatalogReply -> Unit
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
        val id = Uuid.random().toString()
        val previous = session.getAndUpdate { current ->
            if (current.requestId != null) current else ProviderAuthSession(id, prepared = prepared)
        }
        if (previous.requestId != null) return Result.Failure("Authentication is already running.")
        return try {
            gateway.execute(ProviderOperation.Login(provider, method, draftId), requestId = id).map { }
        } finally {
            session.update { current -> if (current.requestId == id) ProviderAuthSession() else current }
            withContext(NonCancellable) {
                if (scope.isActive) state.first { it == session.value.state }
            }
        }
    }

    suspend fun previewPrompt(provider: String, method: String): Result<AuthPrompt?, String> = coroutineScope {
        val previewId = Uuid.random().toString()
        val prompt = async(start = CoroutineStart.UNDISPATCHED) {
            state.mapNotNull { auth -> if (auth.running) auth.prompt else null }.first()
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
                gateway.execute(ProviderOperation.DiscardProvider(previewId)).map { }
            }
        }
        cleanup.flatMap { prepared }
    }

    fun respond(promptId: String, answer: String): Result<Unit, String> {
        val submission = Uuid.random().toString()
        val claimed = session.updateAndGet { current ->
            if (current.requestId == null || !current.state.running || current.state.prompt?.id != promptId || current.state.submission != null) current
            else current.copy(state = current.state.copy(submission = submission))
        }
        if (claimed.state.submission != submission) return Result.Success(Unit)
        return deliverAnswer(promptId, answer, submission)
    }

    fun choose(promptId: String, optionId: String): Result<Unit, String> {
        val prompt = session.value.state.prompt ?: return Result.Success(Unit)
        if (prompt.id != promptId || prompt.type != "select" || prompt.options.none { it.id == optionId }) {
            return Result.Success(Unit)
        }
        return respond(promptId, optionId)
    }

    private fun deliverAnswer(promptId: String, answer: String, submission: String): Result<Unit, String> {
        val sent = gateway.answerAuthentication(promptId, answer)
        session.update { current ->
            if (current.state.submission != submission) current
            else current.copy(state = current.state.copy(
                submission = null,
                prompt = if (sent is Result.Success && current.state.prompt?.id == promptId) null else current.state.prompt,
                message = if (sent is Result.Success && current.state.prompt?.id == promptId) "Submitting response..." else current.state.message,
                error = (sent as? Result.Failure)?.error,
            ))
        }
        return sent
    }
}
