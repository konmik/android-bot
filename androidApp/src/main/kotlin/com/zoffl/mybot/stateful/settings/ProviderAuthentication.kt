package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderAuthUpdate
import com.zoffl.mybot.gateway.settings.ProviderGateway
import com.zoffl.mybot.gateway.settings.ProviderGatewayEvent
import com.zoffl.mybot.gateway.settings.ProviderOperation
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

private data class ProviderAuthSession(val requestId: String? = null, val state: ProviderAuthState = ProviderAuthState())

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
                    is ProviderGatewayEvent.Authentication -> session.update { current ->
                        if (current.requestId != event.requestId || !current.state.running) current
                        else current.copy(state = current.state.receive(event.update))
                    }
                    is ProviderGatewayEvent.Disconnected -> session.update { current ->
                        if (current.requestId == null) current
                        else current.copy(state = current.state.copy(running = false, prompt = null))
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

    suspend fun signIn(provider: String, method: String, draftId: String? = null): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        val id = Uuid.random().toString()
        val previous = session.getAndUpdate { current ->
            if (current.requestId != null) current else ProviderAuthSession(id)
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

    fun respond(promptId: String, answer: String): Result<Unit, String> {
        val submission = Uuid.random().toString()
        val claimed = session.updateAndGet { current ->
            if (current.requestId == null || !current.state.running || current.state.prompt?.id != promptId || current.state.submission != null) current
            else current.copy(state = current.state.copy(submission = submission))
        }
        if (claimed.state.submission != submission) return Result.Success(Unit)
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
