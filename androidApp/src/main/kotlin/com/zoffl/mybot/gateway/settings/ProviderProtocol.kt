package com.zoffl.mybot.gateway.settings

import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.HostSessionKey
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.primitive
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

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

private fun decodeHostEvent(frame: JsonObject): Result<DecodedHostEvent?, String> = captureResult("Invalid provider settings event.") {
    when (val type = frame.primitive("type")?.content) {
        "fatal" -> return Result.Failure(frame.primitive("error")?.content ?: "Provider settings stopped.")
        "catalog" -> DecodedHostEvent.Catalog(appJson.decodeFromJsonElement<ProviderCatalog>(frame.getValue("data")))
        "response" -> {
            val id = frame.primitive("id")?.content ?: return@captureResult null
            val result = if ((frame["success"] as? JsonPrimitive)?.booleanOrNull == true) {
                captureResult("Provider operation failed.") { appJson.decodeFromJsonElement<ProviderCatalog>(frame.getValue("data")) }
            } else Result.Failure(frame.primitive("error")?.content ?: "Provider operation failed.")
            DecodedHostEvent.Reply(id, result)
        }
        "auth_prompt", "auth_prompt_closed", "auth_event" -> {
            val request = frame.primitive("requestId")?.content ?: return@captureResult null
            when (type) {
                "auth_prompt" -> {
                    val prompt = (frame["prompt"] as? JsonObject) ?: return@captureResult null
                    val id = prompt.primitive("id")?.content ?: return@captureResult null
                    val kind = prompt.primitive("type")?.content ?: return@captureResult null
                    val message = prompt.primitive("message")?.content ?: return@captureResult null
                    val placeholder = prompt.primitive("placeholder")?.content
                    val options = prompt["options"]?.jsonArray?.mapNotNull { item ->
                        val o = item as? JsonObject ?: return@mapNotNull null
                        val oid = o.primitive("id")?.content ?: return@mapNotNull null
                        val label = o.primitive("label")?.content ?: return@mapNotNull null
                        AuthOption(oid, label)
                    }.orEmpty()
                    DecodedHostEvent.Prompt(request, id, AuthPrompt(kind, message, placeholder, options))
                }
                "auth_prompt_closed" -> DecodedHostEvent.PromptClosed(request, frame.getValue("promptId").jsonPrimitive.content)
                else -> {
                    val event = frame.getValue("event").jsonObject
                    DecodedHostEvent.Progress(request, ProviderAuthUpdate.Progress(
                        event.primitive("message")?.content ?: event.primitive("instructions")?.content,
                        event.primitive("url")?.content ?: event.primitive("verificationUri")?.content
                            ?: event["links"]?.jsonArray?.firstOrNull()?.jsonObject?.primitive("url")?.content,
                        event.primitive("type")?.content,
                        event.primitive("userCode")?.content,
                    ))
                }
            }
        }
        else -> null
    }
}

@OptIn(ExperimentalUuidApi::class)
class ProviderHostGateway(private val host: AgentHostGateway, ioDispatcher: CoroutineDispatcher) {
    private class ActiveSession(val key: HostSessionKey, val reader: Job)

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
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

    suspend fun getCatalog(context: ProviderContext) = sendRequest("get_catalog", context, login = false)
    suspend fun queryCatalog(context: ProviderContext, query: ProviderQuery) = sendRequest("query_catalog", context, login = false) {
        put("query", appJson.encodeToJsonElement(query))
    }
    suspend fun refreshCatalog(context: ProviderContext) = sendRequest("refresh_catalog", context, login = false)
    suspend fun setDefault(context: ProviderContext, model: ModelRef) = sendRequest("set_default", context, login = false) {
        put("model", appJson.encodeToJsonElement(model))
    }
    suspend fun setEffort(context: ProviderContext, model: ModelRef, level: String) = sendRequest("set_model_effort", context, login = false) {
        put("model", appJson.encodeToJsonElement(model))
        put("level", level)
    }
    suspend fun login(context: ProviderContext, provider: String, method: String, draftId: String?) = sendRequest("login", context, login = true) {
        put("provider", provider)
        put("method", method)
        draftId?.let { put("draftId", it) }
    }
    suspend fun saveProvider(context: ProviderContext, draftId: String) = sendRequest("save_provider", context, login = false) { put("draftId", draftId) }
    suspend fun discardProvider(context: ProviderContext, draftId: String) = sendRequest("discard_provider", context, login = false) { put("draftId", draftId) }

    fun answerAuthentication(answer: String): Result<Unit, String> {
        val (session, promptId) = synchronized(lock) { active to activePromptId }
        if (session == null) return Result.Failure("Provider settings stopped.")
        val target = promptId ?: return Result.Failure("No active authentication prompt.")
        return host.send(session.key, buildJsonObject {
            put("type", "auth_response")
            put("promptId", target)
            put("value", answer)
        })
    }

    private suspend fun sendRequest(
        type: String,
        context: ProviderContext,
        login: Boolean,
        extra: JsonObjectBuilder.() -> Unit = {},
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
            val payload = buildJsonObject {
                put("id", requestId)
                put("type", type)
                put("context", appJson.encodeToJsonElement(context))
                extra()
            }
            host.send(current.key, payload).handleFailure { return@withLock Result.Failure(it) }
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
                host.send(current.key, buildJsonObject { put("type", "cancel_auth"); put("requestId", requestId) }).handleFailure { }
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
