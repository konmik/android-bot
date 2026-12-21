package com.zoffl.mybot.gateway.settings

import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.HostCommand
import com.zoffl.mybot.gateway.runtime.HostSessionKey
import com.zoffl.mybot.gateway.runtime.WireHostEventEnvelope
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

sealed interface ProviderHostEvent {
    data class Catalog(val value: ProviderCatalog) : ProviderHostEvent
    data class Auth(val update: ProviderAuthUpdate) : ProviderHostEvent
    data class Disconnected(val message: String) : ProviderHostEvent
}

private sealed interface DecodedHostEvent {
    data class Catalog(val value: ProviderCatalog) : DecodedHostEvent
    data class Reply(val id: String, val result: Result<ProviderCatalog, String>) : DecodedHostEvent
    data class Prompt(val requestId: String, val promptId: String, val value: AuthPrompt) : DecodedHostEvent
    data class PromptClosed(val requestId: String, val promptId: String) : DecodedHostEvent
    data class Progress(val requestId: String, val update: ProviderAuthUpdate.Progress) : DecodedHostEvent
}

@Serializable
private data class WireHostHeader(
    val type: String? = null,
    val id: String? = null,
    val success: Boolean? = null,
    val error: String? = null,
    val requestId: String? = null,
    val promptId: String? = null,
)

@Serializable
private data class WireCatalogFrame(val data: ProviderCatalog? = null)

@Serializable
private data class WireAuthOption(
    val id: String? = null,
    val label: String? = null,
)

@Serializable
private data class WireAuthPromptPayload(
    val id: String? = null,
    val type: String? = null,
    val message: String? = null,
    val placeholder: String? = null,
    val options: List<WireAuthOption> = emptyList(),
)

@Serializable
private data class WireAuthPromptFrame(val prompt: WireAuthPromptPayload? = null)

@Serializable
private data class WireAuthLink(
    val url: String? = null,
)

@Serializable
private data class WireAuthProgressEvent(
    val message: String? = null,
    val instructions: String? = null,
    val url: String? = null,
    val verificationUri: String? = null,
    val links: List<WireAuthLink> = emptyList(),
    val type: String? = null,
    val userCode: String? = null,
)

@Serializable
private data class WireAuthProgressFrame(val event: WireAuthProgressEvent? = null)

@Serializable
private data class WireProviderCommand(
    val id: String,
    val type: String,
    val context: ProviderContext,
)

@Serializable
private data class WireQueryCatalogCommand(
    val id: String,
    val type: String,
    val context: ProviderContext,
    val query: ProviderQuery,
)

@Serializable
private data class WireSetDefaultCommand(
    val id: String,
    val type: String,
    val context: ProviderContext,
    val model: ModelRef,
)

@Serializable
private data class WireSetEffortCommand(
    val id: String,
    val type: String,
    val context: ProviderContext,
    val model: ModelRef,
    val level: String,
)

@Serializable
private data class WireLoginCommand(
    val id: String,
    val type: String,
    val context: ProviderContext,
    val provider: String,
    val method: String,
)

@Serializable
private data class WireLoginDraftCommand(
    val id: String,
    val type: String,
    val context: ProviderContext,
    val provider: String,
    val method: String,
    val draftId: String,
)

@Serializable
private data class WireDraftCommand(
    val id: String,
    val type: String,
    val context: ProviderContext,
    val draftId: String,
)

@Serializable
private data class WireAuthResponseCommand(
    val type: String,
    val promptId: String,
    val value: String,
)

@Serializable
private data class WireCancelAuthCommand(
    val type: String,
    val requestId: String,
)

private fun hostEventDecoders(): Map<String, (WireHostHeader, String) -> Result<DecodedHostEvent?, String>> = mapOf(
    "fatal" to ::decodeFatalHostEvent,
    "catalog" to ::decodeCatalogHostEvent,
    "response" to { wire, frame -> Result.Success(decodeResponse(wire, frame)) },
    "auth_prompt" to { wire, frame -> Result.Success(decodeAuthPrompt(wire, frame)) },
    "auth_prompt_closed" to ::decodeAuthPromptClosed,
    "auth_event" to ::decodeAuthProgress,
)

private fun decodeHostEvent(frame: String): Result<DecodedHostEvent?, String> =
    captureResult("Invalid provider settings event.") {
        val wire = appJson.decodeFromString<WireHostEventEnvelope<WireHostHeader>>(frame).event
        val decoder = hostEventDecoders()[wire.type] ?: return@captureResult Result.Success(null)
        decoder(wire, frame)
    }.flatMap { it }

private fun decodeFatalHostEvent(wire: WireHostHeader, frame: String): Result<DecodedHostEvent?, String> =
    Result.Failure(wire.error ?: "Provider settings stopped.")

private fun decodeCatalogHostEvent(wire: WireHostHeader, frame: String): Result<DecodedHostEvent?, String> {
    val data = appJson.decodeFromString<WireHostEventEnvelope<WireCatalogFrame>>(frame).event.data
        ?: return Result.Failure("Invalid provider settings event.")
    return Result.Success(DecodedHostEvent.Catalog(data))
}

private fun decodeAuthPromptClosed(wire: WireHostHeader, frame: String): Result<DecodedHostEvent?, String> {
    val request = wire.requestId ?: return Result.Success(null)
    val promptId = wire.promptId ?: return Result.Failure("Invalid provider settings event.")
    return Result.Success(DecodedHostEvent.PromptClosed(request, promptId))
}

private fun decodeResponse(wire: WireHostHeader, frame: String): DecodedHostEvent.Reply? {
    val id = wire.id ?: return null
    val result = if (wire.success == true) {
        captureResult("Provider operation failed.") {
            appJson.decodeFromString<WireHostEventEnvelope<WireCatalogFrame>>(frame).event.data
        }.flatMap { catalog ->
            if (catalog != null) Result.Success(catalog) else Result.Failure("Provider operation failed.")
        }
    } else {
        Result.Failure(wire.error ?: "Provider operation failed.")
    }
    return DecodedHostEvent.Reply(id, result)
}

private fun decodeAuthPrompt(wire: WireHostHeader, frame: String): DecodedHostEvent.Prompt? {
    val request = wire.requestId ?: return null
    val prompt = decodePromptPayload(frame) ?: return null
    return buildAuthPrompt(request, prompt)
}

private fun decodePromptPayload(frame: String): WireAuthPromptPayload? {
    val decoded = captureResult("Invalid provider settings event.") {
        appJson.decodeFromString<WireHostEventEnvelope<WireAuthPromptFrame>>(frame).event.prompt
    }
    return if (decoded is Result.Success) decoded.value else null
}

private fun buildAuthPrompt(request: String, prompt: WireAuthPromptPayload): DecodedHostEvent.Prompt? {
    val id = prompt.id ?: return null
    val kind = prompt.type ?: return null
    val message = prompt.message ?: return null
    val options = parseAuthOptions(prompt.options)
    return DecodedHostEvent.Prompt(request, id, AuthPrompt(kind, message, prompt.placeholder, options))
}

private fun parseAuthOptions(rawOptions: List<WireAuthOption>): List<AuthOption> {
    val options = mutableListOf<AuthOption>()
    for (option in rawOptions) {
        toAuthOption(option)?.let(options::add)
    }
    return options
}

private fun toAuthOption(option: WireAuthOption): AuthOption? {
    val optionId = option.id ?: return null
    val label = option.label ?: return null
    return AuthOption(optionId, label)
}

private fun decodeAuthProgress(wire: WireHostHeader, frame: String): Result<DecodedHostEvent?, String> {
    val request = wire.requestId ?: return Result.Success(null)
    return captureResult("Invalid provider settings event.") {
        buildAuthProgress(request, frame)
    }.flatMap { it }
}

private fun buildAuthProgress(request: String, frame: String): Result<DecodedHostEvent?, String> {
    val event = appJson.decodeFromString<WireHostEventEnvelope<WireAuthProgressFrame>>(frame).event.event
        ?: return Result.Failure("Invalid provider settings event.")
    val update = ProviderAuthUpdate.Progress(
        event.message ?: event.instructions,
        resolveProgressUrl(event),
        event.type,
        event.userCode,
    )
    return Result.Success(DecodedHostEvent.Progress(request, update))
}

private fun resolveProgressUrl(event: WireAuthProgressEvent): String? =
    event.url ?: event.verificationUri ?: firstLinkUrl(event.links)

private fun firstLinkUrl(links: List<WireAuthLink>): String? =
    if (links.isEmpty()) null else links[0].url

@OptIn(ExperimentalUuidApi::class)
class ProviderHostGateway(private val host: AgentHostGateway, dispatchers: AppDispatchers) {
    private class ActiveSession(val key: HostSessionKey, val reader: Job)

    private class RequestAttempt(
        val requestId: String,
        val session: ActiveSession,
        val reply: Channel<Result<ProviderCatalog, String>>,
        val login: Boolean,
        var sentLogin: Boolean = false,
        var succeeded: Boolean = false,
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val requests = Mutex()
    private val lock = Any()
    private val eventStream = MutableSharedFlow<ProviderHostEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: Flow<ProviderHostEvent> = eventStream.asSharedFlow()

    private var active: ActiveSession? = null
    private var activeRequestId: String? = null
    private var activeLoginId: String? = null
    private var activePromptId: String? = null
    private var replyChannel: Channel<Result<ProviderCatalog, String>>? = null

    fun isConnected(): Boolean = synchronized(lock) { active != null }

    suspend fun connect(cwd: String, owner: String, displayPolicy: DisplayPolicy): Result<Unit, String> {
        if (isConnected()) return Result.Success(Unit)
        return openAndInstallSession(cwd, owner, displayPolicy)
    }

    private suspend fun openAndInstallSession(
        cwd: String,
        owner: String,
        displayPolicy: DisplayPolicy,
    ): Result<Unit, String> {
        val key = host.openSession(Uuid.random().toString(), cwd, owner, displayPolicy, settings = true)
            .getOrElse { return Result.Failure(it) }
        return installOpenedSession(key)
    }

    private suspend fun installOpenedSession(key: HostSessionKey): Result<Unit, String> {
        var result: Result<Unit, String>? = null
        return try {
            result = createAndRegisterSession(key)
            result
        } finally {
            closeSessionIfNotInstalled(result, key)
        }
    }

    private suspend fun closeSessionIfNotInstalled(result: Result<Unit, String>?, key: HostSessionKey) {
        if (result !is Result.Success) closeSessionNonCancellable(key)
    }

    private suspend fun closeSessionNonCancellable(key: HostSessionKey) {
        withContext(NonCancellable) {
            host.closeSession(key)
            withTimeoutOrNull(5_000) { host.awaitClosed(key) }
        }
    }

    private suspend fun createAndRegisterSession(key: HostSessionKey): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        val session = startSessionReader(key)
        return registerActiveSession(session)
    }

    private fun startSessionReader(key: HostSessionKey): ActiveSession {
        var created: ActiveSession? = null
        val reader = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            runSessionReader(key) { created }
        }
        val session = ActiveSession(key, reader)
        created = session
        return session
    }

    private suspend fun runSessionReader(key: HostSessionKey, currentSession: () -> ActiveSession?) {
        try {
            host.events(key).collect { frame ->
                currentSession()?.let { handleIncomingFrame(it, frame) }
            }
            disconnectIfCreated(currentSession(), "Provider settings stopped.")
        } catch (cancelled: CancellationException) {
            disconnectIfCreated(currentSession(), "Provider settings stopped.")
            throw cancelled
        } catch (error: Exception) {
            disconnectIfCreated(currentSession(), providerStoppedMessage(error))
        }
    }

    private fun handleIncomingFrame(session: ActiveSession, frame: Result<String, String>) {
        val decoded = frame.flatMap(::decodeHostEvent)
        if (decoded is Result.Failure) {
            handleDisconnect(session, decoded.error)
            return
        }
        handleDecodedEvent(session, (decoded as Result.Success).value)
    }

    private fun handleDecodedEvent(session: ActiveSession, event: DecodedHostEvent?) {
        if (event != null) handleEvent(session, event)
    }

    private fun disconnectIfCreated(session: ActiveSession?, message: String) {
        if (session != null) handleDisconnect(session, message)
    }

    private fun providerStoppedMessage(error: Exception): String =
        error.message ?: "Provider settings stopped."

    private fun registerActiveSession(session: ActiveSession): Result<Unit, String> = synchronized(lock) {
        if (active != null) return Result.Failure("Provider settings already connected.")
        active = session
        Result.Success(Unit)
    }

    suspend fun disconnect(): Result<Unit, String> {
        val current = synchronized(lock) { detachLocked("Provider settings stopped.", emitEvent = false) } ?: return Result.Success(Unit)
        current.reader.cancel()
        host.closeSession(current.key)
        return host.awaitClosed(current.key)
    }

    suspend fun close(): Result<Unit, String> {
        val result = disconnect()
        scope.cancel()
        return result
    }

    suspend fun getCatalog(context: ProviderContext) = sendRequest(login = false) { id ->
        HostCommand(WireProviderCommand.serializer(), WireProviderCommand(id, "get_catalog", context))
    }

    suspend fun queryCatalog(context: ProviderContext, query: ProviderQuery) = sendRequest(login = false) { id ->
        HostCommand(WireQueryCatalogCommand.serializer(), WireQueryCatalogCommand(id, "query_catalog", context, query))
    }

    suspend fun refreshCatalog(context: ProviderContext) = sendRequest(login = false) { id ->
        HostCommand(WireProviderCommand.serializer(), WireProviderCommand(id, "refresh_catalog", context))
    }

    suspend fun setDefault(context: ProviderContext, model: ModelRef) = sendRequest(login = false) { id ->
        HostCommand(WireSetDefaultCommand.serializer(), WireSetDefaultCommand(id, "set_default", context, model))
    }

    suspend fun setEffort(context: ProviderContext, model: ModelRef, level: String) = sendRequest(login = false) { id ->
        HostCommand(WireSetEffortCommand.serializer(), WireSetEffortCommand(id, "set_model_effort", context, model, level))
    }

    suspend fun login(context: ProviderContext, provider: String, method: String, draftId: String?) = sendRequest(login = true) { id ->
        if (draftId == null) {
            HostCommand(WireLoginCommand.serializer(), WireLoginCommand(id, "login", context, provider, method))
        } else {
            HostCommand(WireLoginDraftCommand.serializer(), WireLoginDraftCommand(id, "login", context, provider, method, draftId))
        }
    }

    suspend fun saveProvider(context: ProviderContext, draftId: String) = sendRequest(login = false) { id ->
        HostCommand(WireDraftCommand.serializer(), WireDraftCommand(id, "save_provider", context, draftId))
    }

    suspend fun discardProvider(context: ProviderContext, draftId: String) = sendRequest(login = false) { id ->
        HostCommand(WireDraftCommand.serializer(), WireDraftCommand(id, "discard_provider", context, draftId))
    }

    fun answerAuthentication(answer: String): Result<Unit, String> {
        val (session, promptId) = synchronized(lock) { active to activePromptId }
        if (session == null) return Result.Failure("Provider settings stopped.")
        val target = promptId ?: return Result.Failure("No active authentication prompt.")
        return host.send(
            session.key,
            HostCommand(WireAuthResponseCommand.serializer(), WireAuthResponseCommand("auth_response", target, answer)),
        )
    }

    private suspend fun sendRequest(
        login: Boolean,
        buildPayload: (String) -> HostCommand<*>,
    ): Result<ProviderCatalog, String> = requests.withLock {
        executeRequestLocked(login, buildPayload)
    }

    private suspend fun executeRequestLocked(
        login: Boolean,
        buildPayload: (String) -> HostCommand<*>,
    ): Result<ProviderCatalog, String> {
        val attempt = beginRequest(login) ?: return Result.Failure("Provider settings stopped.")
        return try {
            runRequestAttempt(attempt, buildPayload)
        } finally {
            finishRequest(attempt)
        }
    }

    private fun beginRequest(login: Boolean): RequestAttempt? {
        val requestId = Uuid.random().toString()
        val reply = Channel<Result<ProviderCatalog, String>>(1)
        val session = synchronized(lock) { registerRequestLocked(requestId, login, reply) } ?: return null
        return RequestAttempt(requestId, session, reply, login)
    }

    private fun registerRequestLocked(
        requestId: String,
        login: Boolean,
        reply: Channel<Result<ProviderCatalog, String>>,
    ): ActiveSession? {
        val session = active ?: return null
        activeRequestId = requestId
        activeLoginId = if (login) requestId else null
        activePromptId = null
        replyChannel = reply
        return session
    }

    private suspend fun runRequestAttempt(
        attempt: RequestAttempt,
        buildPayload: (String) -> HostCommand<*>,
    ): Result<ProviderCatalog, String> {
        currentCoroutineContext().ensureActive()
        val sent = host.send(attempt.session.key, buildPayload(attempt.requestId))
        if (sent is Result.Failure) return sent
        attempt.sentLogin = attempt.login
        val response = awaitRequestReply(attempt)
        return finalizeRequestResponse(attempt, response)
    }

    private suspend fun awaitRequestReply(attempt: RequestAttempt): Result<ProviderCatalog, String> = try {
        withTimeout(requestTimeoutMs(attempt.login).milliseconds) { attempt.reply.receive() }
    } catch (_: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        Result.Failure("Provider operation timed out.")
    }

    private fun requestTimeoutMs(login: Boolean): Long = if (login) 600_000L else 60_000L

    private fun finalizeRequestResponse(
        attempt: RequestAttempt,
        response: Result<ProviderCatalog, String>,
    ): Result<ProviderCatalog, String> = synchronized(lock) {
        if (response is Result.Failure) return response
        if (active !== attempt.session) return Result.Failure("Provider settings stopped.")
        attempt.succeeded = true
        response
    }

    private fun finishRequest(attempt: RequestAttempt) {
        if (attempt.sentLogin && !attempt.succeeded) {
            val cancelPayload = HostCommand(WireCancelAuthCommand.serializer(), WireCancelAuthCommand("cancel_auth", attempt.requestId))
            host.send(attempt.session.key, cancelPayload).handleFailure { }
        }
        clearRequestState(attempt.requestId)
    }

    private fun clearRequestState(requestId: String) {
        synchronized(lock) {
            if (activeRequestId == requestId) {
                activeRequestId = null
                activeLoginId = null
                activePromptId = null
                replyChannel = null
            }
        }
    }

    private fun handleEvent(session: ActiveSession, event: DecodedHostEvent) {
        synchronized(lock) {
            if (active !== session) return
            dispatchDecodedEventLocked(event)
        }
    }

    private fun dispatchDecodedEventLocked(event: DecodedHostEvent) {
        if (event is DecodedHostEvent.Catalog) {
            eventStream.tryEmit(ProviderHostEvent.Catalog(event.value))
        } else if (event is DecodedHostEvent.Reply) {
            handleReplyEventLocked(event)
        } else {
            dispatchAuthEventLocked(event)
        }
    }

    private fun handleReplyEventLocked(event: DecodedHostEvent.Reply) {
        if (event.id == activeRequestId) replyChannel?.trySend(event.result)
    }

    private fun dispatchAuthEventLocked(event: DecodedHostEvent) {
        when (event) {
            is DecodedHostEvent.Prompt -> handlePromptEventLocked(event)
            is DecodedHostEvent.PromptClosed -> handlePromptClosedEventLocked(event)
            is DecodedHostEvent.Progress -> handleProgressEventLocked(event)
            else -> Unit
        }
    }

    private fun handlePromptEventLocked(event: DecodedHostEvent.Prompt) {
        if (event.requestId != activeLoginId) return
        activePromptId = event.promptId
        eventStream.tryEmit(ProviderHostEvent.Auth(ProviderAuthUpdate.Prompt(event.value)))
    }

    private fun handlePromptClosedEventLocked(event: DecodedHostEvent.PromptClosed) {
        if (event.requestId != activeLoginId || activePromptId != event.promptId) return
        activePromptId = null
        eventStream.tryEmit(ProviderHostEvent.Auth(ProviderAuthUpdate.PromptClosed))
    }

    private fun handleProgressEventLocked(event: DecodedHostEvent.Progress) {
        if (event.requestId == activeLoginId) eventStream.tryEmit(ProviderHostEvent.Auth(event.update))
    }

    private fun handleDisconnect(session: ActiveSession, message: String) {
        val detached = synchronized(lock) {
            if (active !== session) return
            detachLocked(message, emitEvent = true)
        } ?: return
        host.closeSession(detached.key)
    }

    private fun detachLocked(message: String, emitEvent: Boolean): ActiveSession? {
        val current = active ?: return null
        active = null
        activeRequestId = null
        activeLoginId = null
        activePromptId = null
        replyChannel?.trySend(Result.Failure(message))
        replyChannel = null
        if (emitEvent) eventStream.tryEmit(ProviderHostEvent.Disconnected(message))
        return current
    }
}
