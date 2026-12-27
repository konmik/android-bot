package com.zoffl.android.bot.gateway.settings

import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.HostCommand
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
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
import kotlinx.coroutines.cancelAndJoin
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
    data class Auth(val requestId: String, val update: ProviderAuthUpdate) : ProviderHostEvent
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

    private var closed: Boolean = false
    private var active: ActiveSession? = null
    private var activeRequestId: String? = null
    private var activeLoginId: String? = null
    private var activePromptId: String? = null
    private var replyChannel: Channel<Result<ProviderCatalog, String>>? = null

    fun isConnected(): Boolean = synchronized(lock) { active != null }

    suspend fun connect(cwd: String, owner: String, displayPolicy: DisplayPolicy): Result<Unit, String> {
        synchronized(lock) {
            if (closed) return Result.Failure("Provider settings are closed.")
            if (active != null) return Result.Success(Unit)
        }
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
            if (result !is Result.Success) closeSessionNonCancellable(key)
        }
    }

    private suspend fun closeSessionNonCancellable(key: HostSessionKey) {
        withContext(NonCancellable) {
            host.closeSession(key)
            withTimeoutOrNull(5_000) { host.awaitClosed(key) }
        }
    }

    private suspend fun createAndRegisterSession(key: HostSessionKey): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        val sessionEvents = host.events(key)
        lateinit var session: ActiveSession
        val reader = scope.launch(start = CoroutineStart.LAZY) {
            runSessionReader(session, sessionEvents)
        }
        session = ActiveSession(key, reader)
        val registered = registerActiveSession(session)
        if (registered is Result.Failure) {
            reader.cancel()
            return registered
        }
        reader.start()
        return registered
    }

    private suspend fun runSessionReader(session: ActiveSession, sessionEvents: Flow<Result<String, String>>) {
        try {
            sessionEvents.collect { frame ->
                handleIncomingFrame(session, frame)
            }
            handleDisconnect(session, "Provider settings stopped.")
        } catch (cancelled: CancellationException) {
            handleDisconnect(session, "Provider settings stopped.")
            throw cancelled
        } catch (error: Exception) {
            handleDisconnect(session, error.message ?: "Provider settings stopped.")
        }
    }

    private fun handleIncomingFrame(session: ActiveSession, frame: Result<String, String>) {
        val decoded = frame.flatMap(::decodeProviderHostEvent)
        if (decoded is Result.Failure) {
            handleDisconnect(session, decoded.error)
            return
        }
        (decoded as Result.Success).value?.let { handleEvent(session, it) }
    }

    private fun registerActiveSession(session: ActiveSession): Result<Unit, String> = synchronized(lock) {
        if (closed) return Result.Failure("Provider settings are closed.")
        if (active != null) return Result.Failure("Provider settings already connected.")
        active = session
        Result.Success(Unit)
    }

    suspend fun disconnect(): Result<Unit, String> {
        val current = synchronized(lock) { detachLocked("Provider settings stopped.", emitEvent = false) } ?: return Result.Success(Unit)
        current.reader.cancelAndJoin()
        host.closeSession(current.key)
        return host.awaitClosed(current.key)
    }

    suspend fun close(): Result<Unit, String> {
        val current = synchronized(lock) {
            closed = true
            detachLocked("Provider settings are closed.", emitEvent = false)
        }
        return try {
            if (current == null) {
                Result.Success(Unit)
            } else {
                current.reader.cancelAndJoin()
                host.closeSession(current.key)
                host.awaitClosed(current.key)
            }
        } finally {
            scope.cancel()
        }
    }

    suspend fun getCatalog(context: ProviderContext): Result<ProviderCatalog, String> {
        val id = Uuid.random().toString()
        return sendRequest(id, encodeProviderCommand(id, "get_catalog", context), login = false)
    }

    suspend fun queryCatalog(context: ProviderContext, query: ProviderQuery): Result<ProviderCatalog, String> {
        val id = Uuid.random().toString()
        return sendRequest(id, encodeQueryCatalogCommand(id, context, query), login = false)
    }

    suspend fun refreshCatalog(context: ProviderContext): Result<ProviderCatalog, String> {
        val id = Uuid.random().toString()
        return sendRequest(id, encodeProviderCommand(id, "refresh_catalog", context), login = false)
    }

    suspend fun setDefault(context: ProviderContext, model: ModelRef): Result<ProviderCatalog, String> {
        val id = Uuid.random().toString()
        return sendRequest(id, encodeSetDefaultCommand(id, context, model), login = false)
    }

    suspend fun setEffort(context: ProviderContext, model: ModelRef, level: String): Result<ProviderCatalog, String> {
        val id = Uuid.random().toString()
        return sendRequest(id, encodeSetEffortCommand(id, context, model, level), login = false)
    }

    suspend fun login(
        context: ProviderContext,
        provider: String,
        method: String,
        draftId: String?,
        requestId: String = Uuid.random().toString(),
    ): Result<ProviderCatalog, String> =
        sendRequest(requestId, encodeLoginCommand(requestId, context, provider, method, draftId), login = true)

    suspend fun saveProvider(context: ProviderContext, draftId: String): Result<ProviderCatalog, String> {
        val id = Uuid.random().toString()
        return sendRequest(id, encodeDraftCommand(id, "save_provider", context, draftId), login = false)
    }

    suspend fun discardProvider(context: ProviderContext, draftId: String): Result<ProviderCatalog, String> {
        val id = Uuid.random().toString()
        return sendRequest(id, encodeDraftCommand(id, "discard_provider", context, draftId), login = false)
    }

    suspend fun logoutProvider(context: ProviderContext, provider: String): Result<ProviderCatalog, String> {
        val id = Uuid.random().toString()
        return sendRequest(id, encodeLogoutProviderCommand(id, context, provider), login = false)
    }

    fun answerAuthentication(answer: String, requestId: String? = null, promptId: String? = null): Result<Unit, String> {
        val (session, targetPromptId) = synchronized(lock) { resolveActivePromptTargetLocked(requestId, promptId) }
        if (session == null) return Result.Failure("Provider settings stopped.")
        val target = targetPromptId ?: return Result.Failure("No active authentication prompt.")
        return host.send(session.key, encodeAuthResponseCommand(target, answer))
    }

    private fun resolveActivePromptTargetLocked(requestId: String?, promptId: String?): Pair<ActiveSession?, String?> {
        val matches = matchesOptionalId(requestId, activeLoginId) && matchesOptionalId(promptId, activePromptId)
        return active to activePromptId.takeIf { matches }
    }

    private fun matchesOptionalId(expected: String?, actual: String?): Boolean =
        expected == null || actual == expected

    private suspend fun sendRequest(
        requestId: String,
        command: HostCommand<*>,
        login: Boolean,
    ): Result<ProviderCatalog, String> = requests.withLock {
        executeRequestLocked(requestId, command, login)
    }

    private suspend fun executeRequestLocked(
        requestId: String,
        command: HostCommand<*>,
        login: Boolean,
    ): Result<ProviderCatalog, String> {
        val attempt = beginRequest(login, requestId) ?: return Result.Failure("Provider settings stopped.")
        return try {
            runRequestAttempt(attempt, command)
        } finally {
            finishRequest(attempt)
        }
    }

    private fun beginRequest(login: Boolean, requestId: String): RequestAttempt? {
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
        command: HostCommand<*>,
    ): Result<ProviderCatalog, String> {
        currentCoroutineContext().ensureActive()
        val sent = host.send(attempt.session.key, command)
        if (sent is Result.Failure) return sent
        attempt.sentLogin = attempt.login
        val response = awaitRequestReply(attempt)
        return finalizeRequestResponse(attempt, response)
    }

    private suspend fun awaitRequestReply(attempt: RequestAttempt): Result<ProviderCatalog, String> = try {
        val timeoutMs = if (attempt.login) 600_000L else 60_000L
        withTimeout(timeoutMs.milliseconds) { attempt.reply.receive() }
    } catch (_: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        Result.Failure("Provider operation timed out.")
    }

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
        clearRequestState(attempt.requestId)
        if (attempt.sentLogin && !attempt.succeeded) {
            host.send(attempt.session.key, encodeCancelAuthCommand(attempt.requestId)).handleFailure { }
        }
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
        when (event) {
            is DecodedProviderHostEvent.Catalog -> eventStream.tryEmit(ProviderHostEvent.Catalog(event.value))
            is DecodedProviderHostEvent.Reply -> handleReplyEventLocked(event)
            is DecodedProviderHostEvent.Prompt -> handlePromptEventLocked(event)
            is DecodedProviderHostEvent.PromptClosed -> handlePromptClosedEventLocked(event)
            is DecodedProviderHostEvent.Progress -> handleProgressEventLocked(event)
        }
    }

    private fun handleReplyEventLocked(event: DecodedProviderHostEvent.Reply) {
        if (event.id == activeRequestId) replyChannel?.trySend(event.result)
    }

    private fun handlePromptEventLocked(event: DecodedProviderHostEvent.Prompt) {
        if (event.requestId != activeLoginId) return
        activePromptId = event.promptId
        eventStream.tryEmit(ProviderHostEvent.Auth(event.requestId, ProviderAuthUpdate.Prompt(event.promptId, event.value)))
    }

    private fun handlePromptClosedEventLocked(event: DecodedProviderHostEvent.PromptClosed) {
        if (event.requestId != activeLoginId || activePromptId != event.promptId) return
        activePromptId = null
        eventStream.tryEmit(ProviderHostEvent.Auth(event.requestId, ProviderAuthUpdate.PromptClosed(event.promptId)))
    }

    private fun handleProgressEventLocked(event: DecodedProviderHostEvent.Progress) {
        if (event.requestId == activeLoginId) eventStream.tryEmit(ProviderHostEvent.Auth(event.requestId, event.update))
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
