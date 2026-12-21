package com.zoffl.mybot.gateway.settings

import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.HostCommand
import com.zoffl.mybot.gateway.runtime.HostSessionKey
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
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

sealed interface ProviderHostEvent {
    data class Catalog(val value: ProviderCatalog) : ProviderHostEvent
    data class Auth(val update: ProviderAuthUpdate) : ProviderHostEvent
    data class Disconnected(val message: String) : ProviderHostEvent
}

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
        val decoded = frame.flatMap(::decodeProviderHostEvent)
        if (decoded is Result.Failure) {
            handleDisconnect(session, decoded.error)
            return
        }
        handleDecodedEvent(session, (decoded as Result.Success).value)
    }

    private fun handleDecodedEvent(session: ActiveSession, event: DecodedProviderHostEvent?) {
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
        encodeProviderCommand(id, "get_catalog", context)
    }

    suspend fun queryCatalog(context: ProviderContext, query: ProviderQuery) = sendRequest(login = false) { id ->
        encodeQueryCatalogCommand(id, context, query)
    }

    suspend fun refreshCatalog(context: ProviderContext) = sendRequest(login = false) { id ->
        encodeProviderCommand(id, "refresh_catalog", context)
    }

    suspend fun setDefault(context: ProviderContext, model: ModelRef) = sendRequest(login = false) { id ->
        encodeSetDefaultCommand(id, context, model)
    }

    suspend fun setEffort(context: ProviderContext, model: ModelRef, level: String) = sendRequest(login = false) { id ->
        encodeSetEffortCommand(id, context, model, level)
    }

    suspend fun login(context: ProviderContext, provider: String, method: String, draftId: String?) = sendRequest(login = true) { id ->
        encodeLoginCommand(id, context, provider, method, draftId)
    }

    suspend fun saveProvider(context: ProviderContext, draftId: String) = sendRequest(login = false) { id ->
        encodeDraftCommand(id, "save_provider", context, draftId)
    }

    suspend fun discardProvider(context: ProviderContext, draftId: String) = sendRequest(login = false) { id ->
        encodeDraftCommand(id, "discard_provider", context, draftId)
    }

    fun answerAuthentication(answer: String): Result<Unit, String> {
        val (session, promptId) = synchronized(lock) { active to activePromptId }
        if (session == null) return Result.Failure("Provider settings stopped.")
        val target = promptId ?: return Result.Failure("No active authentication prompt.")
        return host.send(session.key, encodeAuthResponseCommand(target, answer))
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
            host.send(attempt.session.key, encodeCancelAuthCommand(attempt.requestId)).handleFailure { }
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

    private fun handleEvent(session: ActiveSession, event: DecodedProviderHostEvent) {
        synchronized(lock) {
            if (active !== session) return
            dispatchDecodedEventLocked(event)
        }
    }

    private fun dispatchDecodedEventLocked(event: DecodedProviderHostEvent) {
        if (event is DecodedProviderHostEvent.Catalog) {
            eventStream.tryEmit(ProviderHostEvent.Catalog(event.value))
        } else if (event is DecodedProviderHostEvent.Reply) {
            handleReplyEventLocked(event)
        } else {
            dispatchAuthEventLocked(event)
        }
    }

    private fun handleReplyEventLocked(event: DecodedProviderHostEvent.Reply) {
        if (event.id == activeRequestId) replyChannel?.trySend(event.result)
    }

    private fun dispatchAuthEventLocked(event: DecodedProviderHostEvent) {
        when (event) {
            is DecodedProviderHostEvent.Prompt -> handlePromptEventLocked(event)
            is DecodedProviderHostEvent.PromptClosed -> handlePromptClosedEventLocked(event)
            is DecodedProviderHostEvent.Progress -> handleProgressEventLocked(event)
            else -> Unit
        }
    }

    private fun handlePromptEventLocked(event: DecodedProviderHostEvent.Prompt) {
        if (event.requestId != activeLoginId) return
        activePromptId = event.promptId
        eventStream.tryEmit(ProviderHostEvent.Auth(ProviderAuthUpdate.Prompt(event.value)))
    }

    private fun handlePromptClosedEventLocked(event: DecodedProviderHostEvent.PromptClosed) {
        if (event.requestId != activeLoginId || activePromptId != event.promptId) return
        activePromptId = null
        eventStream.tryEmit(ProviderHostEvent.Auth(ProviderAuthUpdate.PromptClosed))
    }

    private fun handleProgressEventLocked(event: DecodedProviderHostEvent.Progress) {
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
