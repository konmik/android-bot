package com.zoffl.android.bot.gateway.settings

import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.HostCommand
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.fold
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed interface ProviderHostEvent {
    data class Catalog(val value: ProviderCatalog) : ProviderHostEvent
    data class Auth(val requestId: String, val update: ProviderAuthUpdate) : ProviderHostEvent
    data class Disconnected(val message: String, val owner: String? = null) : ProviderHostEvent
}

sealed interface ProviderRequestFailure {
    data class Failed(val message: String) : ProviderRequestFailure
    data class Disconnected(val message: String) : ProviderRequestFailure
}

fun providerRequestFailureMessage(failure: ProviderRequestFailure): String = when (failure) {
    is ProviderRequestFailure.Failed -> failure.message
    is ProviderRequestFailure.Disconnected -> failure.message
}

private data class CachedHostQuery(
    val context: ProviderContext,
    val query: ProviderQuery,
    val catalog: ProviderCatalog,
)

private data class RequestSpec(
    val requestId: String,
    val command: HostCommand<*>,
    val login: Boolean = false,
    val queryEntry: Pair<ProviderContext, ProviderQuery>? = null,
    val allowRefreshSupersede: Boolean = false,
)

private fun catalogStructureChanged(previous: ProviderCatalog?, next: ProviderCatalog?): Boolean =
    previous?.copy(refreshing = false, refreshError = null) != next?.copy(refreshing = false, refreshError = null)

class ProviderHostGateway(private val host: AgentHostGateway, dispatchers: AppDispatchers) {
    private class ActiveSession(val key: HostSessionKey, val owner: String, val reader: Job)

    private class RequestAttempt(
        val spec: RequestSpec,
        val session: ActiveSession,
        val reply: Channel<Result<ProviderCatalog, String>>,
        val startVersion: Long,
        var sentLogin: Boolean = false,
        var succeeded: Boolean = false,
    )

    private val scope = CoroutineScope(Job() + dispatchers.io)
    private val lifecycle = Mutex()
    private val requests = Mutex()
    private val lock = Any()
    private val eventStream = MutableSharedFlow<ProviderHostEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: Flow<ProviderHostEvent> = eventStream.asSharedFlow()
    private val loadEvents = MutableSharedFlow<Result<ProviderCatalog, String>>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private var closed: Boolean = false
    private var loadingCatalog: Boolean = false
    private var active: ActiveSession? = null
    private var activeRequestId: String? = null
    private var activeLoginId: String? = null
    private var activePromptId: String? = null
    private var replyChannel: Channel<Result<ProviderCatalog, String>>? = null
    private var catalogVersion: Long = 0L
    private var lastCanonicalCatalog: ProviderCatalog? = null
    private val queryCache = ArrayDeque<CachedHostQuery>()

    suspend fun connect(cwd: String, owner: String, displayPolicy: DisplayPolicy): Result<Boolean, String> =
        lifecycle.withLock {
            synchronized(lock) { checkConnectLocked() }?.let { return@withLock it }
            openAndInstallSession(cwd, owner, displayPolicy)
        }

    private fun checkConnectLocked(): Result<Boolean, String>? {
        if (closed) return Result.Failure("Provider settings are closed.")
        if (active != null) return Result.Success(false)
        return null
    }

    private suspend fun openAndInstallSession(cwd: String, owner: String, displayPolicy: DisplayPolicy): Result<Boolean, String> {
        val key = host.openSession(Uuid.random().toString(), cwd, owner, displayPolicy, settings = true)
            .getOrElse { return Result.Failure(it) }
        var result: Result<Boolean, String>? = null
        return try {
            result = createAndRegisterSession(key, owner)
            result
        } finally {
            if (result !is Result.Success) closeSessionNonCancellable(key)
        }
    }

    private suspend fun closeSessionNonCancellable(key: HostSessionKey) {
        withContext(NonCancellable) {
            host.closeSession(key)
            withTimeoutOrNull(5.seconds) { host.awaitClosed(key) }
        }
    }

    private suspend fun createAndRegisterSession(key: HostSessionKey, owner: String): Result<Boolean, String> {
        currentCoroutineContext().ensureActive()
        val sessionEvents = host.events(key)
        val sessionRef = AtomicReference<ActiveSession?>(null)
        val reader = scope.launch(start = CoroutineStart.LAZY) { runSessionReader(sessionRef, sessionEvents) }
        val session = ActiveSession(key, owner, reader)
        sessionRef.set(session)
        val registered = registerActiveSession(session)
        if (registered is Result.Success) reader.start() else reader.cancel()
        return registered
    }

    private suspend fun runSessionReader(sessionRef: AtomicReference<ActiveSession?>, sessionEvents: Flow<Result<String, String>>) {
        try {
            sessionEvents.collect { frame -> sessionRef.get()?.let { handleIncomingFrame(it, frame) } }
            disconnectRef(sessionRef, "Provider settings stopped.")
        } catch (cancelled: CancellationException) {
            disconnectRef(sessionRef, "Provider settings stopped.")
            throw cancelled
        } catch (error: Exception) {
            disconnectRef(sessionRef, disconnectErrorMessage(error))
        }
    }

    private fun disconnectRef(sessionRef: AtomicReference<ActiveSession?>, message: String) {
        sessionRef.get()?.let { handleDisconnect(it, message) }
    }

    private fun disconnectErrorMessage(error: Exception): String = error.message ?: "Provider settings stopped."

    private fun handleIncomingFrame(session: ActiveSession, frame: Result<String, String>) {
        val decoded = frame.flatMap(::decodeProviderHostEvent)
        if (decoded is Result.Failure) {
            handleDisconnect(session, decoded.error)
            return
        }
        (decoded as Result.Success).value?.let { handleEvent(session, it) }
    }

    private fun registerActiveSession(session: ActiveSession): Result<Boolean, String> = synchronized(lock) {
        if (closed) return Result.Failure("Provider settings are closed.")
        if (active != null) return Result.Failure("Provider settings already connected.")
        if (session.reader.isCompleted) return Result.Failure("Provider settings stopped.")
        active = session
        Result.Success(true)
    }

    suspend fun disconnect(): Result<String?, String> = lifecycle.withLock {
        val current = synchronized(lock) { detachLocked("Provider settings stopped.") }
            ?: return@withLock Result.Success(null)
        closeActiveSession(current)
    }

    suspend fun close(): Result<String?, String> {
        synchronized(lock) { closed = true; loadingCatalog = false; queryCache.clear() }
        loadEvents.tryEmit(Result.Failure("Provider settings are closed."))
        return try {
            lifecycle.withLock {
                val current = synchronized(lock) { detachLocked("Provider settings are closed.") }
                if (current == null) Result.Success(null) else closeActiveSession(current)
            }
        } finally {
            scope.cancel()
        }
    }

    private suspend fun closeActiveSession(current: ActiveSession): Result<String?, String> {
        var closedResult: Result<Unit, String> = Result.Success(Unit)
        try {
            current.reader.cancelAndJoin()
        } finally {
            withContext(NonCancellable) {
                host.closeSession(current.key)
                closedResult = withTimeoutOrNull(5.seconds) { host.awaitClosed(current.key) }
                    ?: Result.Failure("Provider settings stopped.")
            }
        }
        return closedResult.map { current.owner }
    }

    private fun cachedQueryLocked(context: ProviderContext, query: ProviderQuery): ProviderCatalog? {
        val index = queryCache.indexOfFirst { it.context == context && it.query == query }
        if (index < 0) return null
        val entry = queryCache.removeAt(index)
        queryCache.addLast(entry)
        return entry.catalog
    }

    suspend fun getCatalogCoalesced(context: ProviderContext): Result<ProviderCatalog, String> {
        currentCoroutineContext().ensureActive()
        return loadEvents.onSubscription { startCoalescedCatalogLoadIfNeeded(context) }.first()
    }

    private fun startCoalescedCatalogLoadIfNeeded(context: ProviderContext) {
        val decision = synchronized(lock) {
            when {
                closed -> -1
                loadingCatalog -> 0
                else -> { loadingCatalog = true; 1 }
            }
        }
        if (decision < 0) loadEvents.tryEmit(Result.Failure("Provider settings are closed."))
        else if (decision > 0) scope.launch { runCoalescedCatalogLoad(context) }
    }

    private suspend fun runCoalescedCatalogLoad(context: ProviderContext) {
        var outcome: Result<ProviderCatalog, String> = Result.Failure("Provider settings are closed.")
        try {
            outcome = getCatalog(context)
        } finally {
            synchronized(lock) { loadingCatalog = false }
            loadEvents.tryEmit(outcome)
        }
    }

    suspend fun getCatalog(context: ProviderContext): Result<ProviderCatalog, String> =
        sendNewRequest { id -> RequestSpec(id, encodeProviderCommand(id, "get_catalog", context)) }

    suspend fun queryCatalog(context: ProviderContext, query: ProviderQuery): Result<ProviderCatalog, ProviderRequestFailure> {
        synchronized(lock) { cachedQueryLocked(context, query) }?.let { return Result.Success(it) }
        return requests.withLock {
            synchronized(lock) { cachedQueryLocked(context, query) }?.let { return@withLock Result.Success(it) }
            val id = Uuid.random().toString()
            executeRequestLocked(RequestSpec(id, encodeQueryCatalogCommand(id, context, query), queryEntry = context to query))
        }
    }

    suspend fun refreshCatalog(context: ProviderContext): Result<ProviderCatalog, ProviderRequestFailure> = requests.withLock {
        val id = Uuid.random().toString()
        executeRequestLocked(RequestSpec(id, encodeProviderCommand(id, "refresh_catalog", context), allowRefreshSupersede = true))
    }

    suspend fun setDefault(context: ProviderContext, model: ModelRef): Result<ProviderCatalog, String> =
        sendNewRequest { id -> RequestSpec(id, encodeSetDefaultCommand(id, context, model)) }

    suspend fun setEffort(context: ProviderContext, model: ModelRef, level: String): Result<ProviderCatalog, String> =
        sendNewRequest { id -> RequestSpec(id, encodeSetEffortCommand(id, context, model, level)) }

    suspend fun login(
        context: ProviderContext,
        provider: String,
        method: String,
        draftId: String?,
        requestId: String = Uuid.random().toString(),
    ): Result<ProviderCatalog, String> =
        sendRequest(RequestSpec(requestId, encodeLoginCommand(requestId, context, provider, method, draftId), login = true))

    suspend fun saveProvider(context: ProviderContext, draftId: String): Result<ProviderCatalog, String> =
        sendNewRequest { id -> RequestSpec(id, encodeDraftCommand(id, "save_provider", context, draftId)) }

    suspend fun discardProvider(context: ProviderContext, draftId: String): Result<ProviderCatalog, String> =
        sendNewRequest { id -> RequestSpec(id, encodeDraftCommand(id, "discard_provider", context, draftId)) }

    suspend fun discardProviderIfConnected(context: ProviderContext, draftId: String): Result<Unit, String> {
        if (!hasActiveSession()) return Result.Success(Unit)
        return discardProviderWhileConnected(context, draftId)
    }

    private fun hasActiveSession(): Boolean = synchronized(lock) { active != null }

    private suspend fun discardProviderWhileConnected(context: ProviderContext, draftId: String): Result<Unit, String> =
        requests.withLock {
            if (!hasActiveSession()) return@withLock Result.Success(Unit)
            val id = Uuid.random().toString()
            executeRequestLocked(RequestSpec(id, encodeDraftCommand(id, "discard_provider", context, draftId)))
                .toUnitResult()
        }

    private fun Result<ProviderCatalog, ProviderRequestFailure>.toUnitResult(): Result<Unit, String> =
        fold({ Result.Success(Unit) }) { Result.Failure(providerRequestFailureMessage(it)) }

    suspend fun logoutProvider(context: ProviderContext, provider: String): Result<ProviderCatalog, String> =
        sendNewRequest { id -> RequestSpec(id, encodeLogoutProviderCommand(id, context, provider)) }

    fun answerAuthentication(answer: String, requestId: String? = null, promptId: String? = null): Result<Unit, String> {
        val [session, targetPromptId] = synchronized(lock) { resolveActivePromptTargetLocked(requestId, promptId) }
        if (session == null) return Result.Failure("Provider settings stopped.")
        val target = targetPromptId ?: return Result.Failure("No active authentication prompt.")
        return host.send(session.key, encodeAuthResponseCommand(target, answer))
    }

    private fun resolveActivePromptTargetLocked(requestId: String?, promptId: String?): Pair<ActiveSession?, String?> {
        val matches = matchesOptionalId(requestId, activeLoginId) and matchesOptionalId(promptId, activePromptId)
        return active to activePromptId.takeIf { matches }
    }

    private fun matchesOptionalId(expected: String?, actual: String?): Boolean = expected == null || actual == expected

    private suspend fun sendNewRequest(build: (String) -> RequestSpec): Result<ProviderCatalog, String> =
        sendRequest(build(Uuid.random().toString()))

    private suspend fun sendRequest(spec: RequestSpec): Result<ProviderCatalog, String> = requests.withLock {
        executeRequestLocked(spec).fold({ Result.Success(it) }) { Result.Failure(providerRequestFailureMessage(it)) }
    }

    private suspend fun executeRequestLocked(spec: RequestSpec): Result<ProviderCatalog, ProviderRequestFailure> {
        val attempt = beginRequest(spec)
            ?: return Result.Failure(ProviderRequestFailure.Disconnected("Provider settings stopped."))
        return try {
            runRequestAttempt(attempt)
        } finally {
            finishRequest(attempt)
        }
    }

    private fun beginRequest(spec: RequestSpec): RequestAttempt? {
        val reply = Channel<Result<ProviderCatalog, String>>(1)
        val attempt = synchronized(lock) {
            val session = active ?: return@synchronized null
            activeRequestId = spec.requestId
            activeLoginId = if (spec.login) spec.requestId else null
            activePromptId = null
            replyChannel = reply
            RequestAttempt(spec, session, reply, catalogVersion)
        }
        if (attempt == null) reply.close()
        return attempt
    }

    private suspend fun runRequestAttempt(attempt: RequestAttempt): Result<ProviderCatalog, ProviderRequestFailure> {
        currentCoroutineContext().ensureActive()
        val sent = host.send(attempt.session.key, attempt.spec.command)
        if (sent is Result.Failure) return finalizeRequestResponse(attempt, sent)
        attempt.sentLogin = attempt.spec.login
        return finalizeRequestResponse(attempt, awaitRequestReply(attempt))
    }

    private suspend fun awaitRequestReply(attempt: RequestAttempt): Result<ProviderCatalog, String> {
        val timeoutMs = if (attempt.spec.login) 600_000L else 60_000L
        val reply = withTimeoutOrNull(timeoutMs.milliseconds) { attempt.reply.receive() }
        if (reply != null) return reply
        currentCoroutineContext().ensureActive()
        return Result.Failure("Provider operation timed out.")
    }

    private fun finalizeRequestResponse(
        attempt: RequestAttempt,
        response: Result<ProviderCatalog, String>,
    ): Result<ProviderCatalog, ProviderRequestFailure> = synchronized(lock) {
        if (active !== attempt.session) return Result.Failure(disconnectedFailure(response))
        if (response is Result.Failure) return Result.Failure(ProviderRequestFailure.Failed(response.error))
        val catalog = (response as Result.Success).value
        if (catalogVersion != attempt.startVersion) return supersededResponseLocked(attempt.spec.allowRefreshSupersede)
        attempt.succeeded = true
        recordSucceededResponseLocked(attempt.spec.queryEntry, catalog)
        Result.Success(catalog)
    }

    private fun disconnectedFailure(response: Result<ProviderCatalog, String>): ProviderRequestFailure =
        ProviderRequestFailure.Disconnected(
            if (response is Result.Failure) response.error else "Provider settings stopped.",
        )

    private fun supersededResponseLocked(allowRefreshSupersede: Boolean): Result<ProviderCatalog, ProviderRequestFailure> {
        if (!allowRefreshSupersede) return Result.Failure(ProviderRequestFailure.Failed("Provider catalog changed."))
        return lastCanonicalCatalog?.let { Result.Success(it) }
            ?: Result.Failure(ProviderRequestFailure.Failed("Provider catalog changed."))
    }

    private fun recordSucceededResponseLocked(queryEntry: Pair<ProviderContext, ProviderQuery>?, catalog: ProviderCatalog) {
        if (queryEntry != null) cacheQueryLocked(queryEntry.first, queryEntry.second, catalog)
        else recordCanonicalCatalogLocked(catalog)
    }

    private fun cacheQueryLocked(context: ProviderContext, query: ProviderQuery, catalog: ProviderCatalog) {
        queryCache.removeAll { it.context == context && it.query == query }
        queryCache.addLast(CachedHostQuery(context, query, catalog))
        while (queryCache.size > 32) queryCache.removeFirst()
    }

    private fun recordCanonicalCatalogLocked(catalog: ProviderCatalog) {
        if (catalogStructureChanged(lastCanonicalCatalog, catalog)) queryCache.clear()
        lastCanonicalCatalog = catalog
    }

    private fun finishRequest(attempt: RequestAttempt) {
        clearRequestState(attempt.spec.requestId)
        attempt.reply.close()
        if (attempt.sentLogin && !attempt.succeeded) {
            host.send(attempt.session.key, encodeCancelAuthCommand(attempt.spec.requestId)).handleFailure { }
        }
    }

    private fun clearRequestState(requestId: String) {
        synchronized(lock) {
            if (activeRequestId == requestId) {
                activeRequestId = null; activeLoginId = null; activePromptId = null; replyChannel = null
            }
        }
    }

    private fun handleEvent(session: ActiveSession, event: DecodedProviderHostEvent) {
        val emitted = synchronized(lock) {
            if (active !== session) return
            processDecodedEventLocked(event)
        }
        emitted?.let(eventStream::tryEmit)
    }

    private fun processDecodedEventLocked(event: DecodedProviderHostEvent): ProviderHostEvent? = when (event) {
        is DecodedProviderHostEvent.Catalog -> {
            catalogVersion++
            recordCanonicalCatalogLocked(event.value)
            ProviderHostEvent.Catalog(event.value)
        }
        is DecodedProviderHostEvent.Reply -> handleReplyEventLocked(event)
        is DecodedProviderHostEvent.Prompt -> handlePromptEventLocked(event)
        is DecodedProviderHostEvent.PromptClosed -> handlePromptClosedEventLocked(event)
        is DecodedProviderHostEvent.Progress -> handleProgressEventLocked(event)
    }

    private fun handleReplyEventLocked(event: DecodedProviderHostEvent.Reply): ProviderHostEvent? {
        if (event.id == activeRequestId) replyChannel?.trySend(event.result)?.let { }
        return null
    }

    private fun handlePromptEventLocked(event: DecodedProviderHostEvent.Prompt): ProviderHostEvent? {
        if (event.requestId != activeLoginId) return null
        activePromptId = event.promptId
        return ProviderHostEvent.Auth(event.requestId, ProviderAuthUpdate.Prompt(event.promptId, event.value))
    }

    private fun handlePromptClosedEventLocked(event: DecodedProviderHostEvent.PromptClosed): ProviderHostEvent? {
        if ((event.requestId != activeLoginId) or (activePromptId != event.promptId)) return null
        activePromptId = null
        return ProviderHostEvent.Auth(event.requestId, ProviderAuthUpdate.PromptClosed(event.promptId))
    }

    private fun handleProgressEventLocked(event: DecodedProviderHostEvent.Progress): ProviderHostEvent? =
        if (event.requestId == activeLoginId) ProviderHostEvent.Auth(event.requestId, event.update) else null

    private fun handleDisconnect(session: ActiveSession, message: String) {
        val detached = synchronized(lock) {
            if (active !== session) return
            detachLocked(message)
        } ?: return
        eventStream.tryEmit(ProviderHostEvent.Disconnected(message, detached.owner))
        host.closeSession(detached.key)
    }

    private fun detachLocked(message: String): ActiveSession? {
        val current = active ?: return null
        active = null; activeRequestId = null; activeLoginId = null; activePromptId = null
        replyChannel?.trySend(Result.Failure(message))?.let { }
        replyChannel = null
        updateCanonicalOnDetachLocked(message)
        return current
    }

    private fun updateCanonicalOnDetachLocked(message: String) {
        val previous = lastCanonicalCatalog ?: return
        val detached = previous.copy(
            refreshing = false,
            refreshError = if (previous.refreshing) message else previous.refreshError,
            connectedDraftId = null,
        )
        if (catalogStructureChanged(previous, detached)) queryCache.clear()
        lastCanonicalCatalog = detached
    }
}
