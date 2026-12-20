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

private fun decodeHostEvent(frame: String): Result<DecodedHostEvent?, String> = captureResult("Invalid provider settings event.") {
    val wire = appJson.decodeFromString<WireHostEventEnvelope<WireHostHeader>>(frame).event
    when (wire.type) {
        "fatal" -> return Result.Failure(wire.error ?: "Provider settings stopped.")
        "catalog" -> {
            val data = appJson.decodeFromString<WireHostEventEnvelope<WireCatalogFrame>>(frame).event.data
                ?: return Result.Failure("Invalid provider settings event.")
            DecodedHostEvent.Catalog(data)
        }
        "response" -> decodeResponse(wire, frame)
        "auth_prompt" -> decodeAuthPrompt(wire, frame)
        "auth_prompt_closed" -> {
            val request = wire.requestId ?: return@captureResult null
            val promptId = wire.promptId ?: return Result.Failure("Invalid provider settings event.")
            DecodedHostEvent.PromptClosed(request, promptId)
        }
        "auth_event" -> return decodeAuthProgress(wire, frame)
        else -> null
    }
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
    val prompt = captureResult("Invalid provider settings event.") {
        appJson.decodeFromString<WireHostEventEnvelope<WireAuthPromptFrame>>(frame).event.prompt
    }.getOrElse { return null } ?: return null
    val id = prompt.id ?: return null
    val kind = prompt.type ?: return null
    val message = prompt.message ?: return null
    val options = prompt.options.mapNotNull { option ->
        val optionId = option.id ?: return@mapNotNull null
        val label = option.label ?: return@mapNotNull null
        AuthOption(optionId, label)
    }
    return DecodedHostEvent.Prompt(request, id, AuthPrompt(kind, message, prompt.placeholder, options))
}

private fun decodeAuthProgress(wire: WireHostHeader, frame: String): Result<DecodedHostEvent?, String> {
    val request = wire.requestId ?: return Result.Success(null)
    return captureResult("Invalid provider settings event.") {
        val event = appJson.decodeFromString<WireHostEventEnvelope<WireAuthProgressFrame>>(frame).event.event
            ?: return Result.Failure("Invalid provider settings event.")
        DecodedHostEvent.Progress(
            request,
            ProviderAuthUpdate.Progress(
                event.message ?: event.instructions,
                event.url ?: event.verificationUri ?: event.links.firstOrNull()?.url,
                event.type,
                event.userCode,
            ),
        )
    }
}

@OptIn(ExperimentalUuidApi::class)
class ProviderHostGateway(private val host: AgentHostGateway, dispatchers: AppDispatchers) {
    private class ActiveSession(val key: HostSessionKey, val reader: Job)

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
        synchronized(lock) { if (active != null) return Result.Success(Unit) }
        val key = host.openSession(Uuid.random().toString(), cwd, owner, displayPolicy, settings = true).getOrElse { return Result.Failure(it) }
        var installed = false
        try {
            currentCoroutineContext().ensureActive()
            var created: ActiveSession? = null
            val reader = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    host.events(key).collect { frame ->
                        val session = created ?: return@collect
                        when (val decoded = frame.flatMap(::decodeHostEvent)) {
                            is Result.Failure -> handleDisconnect(session, decoded.error)
                            is Result.Success -> decoded.value?.let { handleEvent(session, it) }
                        }
                    }
                    created?.let { handleDisconnect(it, "Provider settings stopped.") }
                } catch (cancelled: CancellationException) {
                    created?.let { handleDisconnect(it, "Provider settings stopped.") }
                    throw cancelled
                } catch (error: Exception) {
                    created?.let { handleDisconnect(it, error.message ?: "Provider settings stopped.") }
                }
            }
            val session = ActiveSession(key, reader)
            created = session
            synchronized(lock) {
                if (active != null) return Result.Failure("Provider settings already connected.")
                active = session
                installed = true
            }
            return Result.Success(Unit)
        } finally {
            if (!installed) withContext(NonCancellable) {
                host.closeSession(key)
                withTimeoutOrNull(5_000) { host.awaitClosed(key) }
            }
        }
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
        val requestId = Uuid.random().toString()
        val reply = Channel<Result<ProviderCatalog, String>>(1)
        val current = synchronized(lock) {
            val session = active ?: return@withLock Result.Failure("Provider settings stopped.")
            activeRequestId = requestId
            activeLoginId = if (login) requestId else null
            activePromptId = null
            replyChannel = reply
            session
        }
        var sentLogin = false
        var succeeded = false
        try {
            currentCoroutineContext().ensureActive()
            host.send(current.key, buildPayload(requestId)).handleFailure { return@withLock Result.Failure(it) }
            sentLogin = login
            val response = try {
                withTimeout((if (login) 600_000 else 60_000).milliseconds) { reply.receive() }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                return@withLock Result.Failure("Provider operation timed out.")
            }
            synchronized(lock) {
                if (response is Result.Failure) return@withLock response
                if (active !== current) return@withLock Result.Failure("Provider settings stopped.")
                succeeded = true
                response
            }
        } finally {
            if (sentLogin && !succeeded) {
                val cancelPayload = HostCommand(WireCancelAuthCommand.serializer(), WireCancelAuthCommand("cancel_auth", requestId))
                host.send(current.key, cancelPayload).handleFailure { }
            }
            synchronized(lock) {
                if (activeRequestId == requestId) {
                    activeRequestId = null
                    activeLoginId = null
                    activePromptId = null
                    replyChannel = null
                }
            }
        }
    }

    private fun handleEvent(session: ActiveSession, event: DecodedHostEvent) {
        synchronized(lock) {
            if (active !== session) return
            when (event) {
                is DecodedHostEvent.Catalog -> eventStream.tryEmit(ProviderHostEvent.Catalog(event.value))
                is DecodedHostEvent.Reply -> if (event.id == activeRequestId) replyChannel?.trySend(event.result)
                is DecodedHostEvent.Prompt -> if (event.requestId == activeLoginId) {
                    activePromptId = event.promptId
                    eventStream.tryEmit(ProviderHostEvent.Auth(ProviderAuthUpdate.Prompt(event.value)))
                }
                is DecodedHostEvent.PromptClosed -> if (event.requestId == activeLoginId && activePromptId == event.promptId) {
                    activePromptId = null
                    eventStream.tryEmit(ProviderHostEvent.Auth(ProviderAuthUpdate.PromptClosed))
                }
                is DecodedHostEvent.Progress -> if (event.requestId == activeLoginId) {
                    eventStream.tryEmit(ProviderHostEvent.Auth(event.update))
                }
            }
        }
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
