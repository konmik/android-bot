package com.zoffl.android.bot.settings

import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.HostCommand
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.gateway.runtime.hostEventEnvelope
import com.zoffl.android.bot.gateway.runtime.toJsonObject
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderContext
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ProviderSetupState
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import java.io.Closeable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

fun assertPartial(client: ProviderHostTestClient): ProviderSetupState = when (val current = client.state.value) {
    is Readiness.Partial -> current.state
    is Readiness.Ready, Readiness.Loading, Readiness.NotSetUp -> throw AssertionError("Expected incomplete provider settings, got $current")
}

fun assertPartialCatalog(client: ProviderHostTestClient): ProviderCatalog = when (val partial = assertPartial(client)) {
    is ProviderSetupState.NeedsDefault -> partial.catalog
    is ProviderSetupState.Failed -> throw AssertionError("Expected catalog setup state, got $partial")
}

fun hasCatalog(state: ProviderState, catalog: ProviderCatalog): Boolean = when (state) {
    is Readiness.Ready -> state.state.catalog == catalog
    is Readiness.Partial -> (state.state as? ProviderSetupState.NeedsDefault)?.catalog == catalog
    Readiness.Loading, Readiness.NotSetUp -> false
}

fun modelRefJson(model: ModelRef): JsonObject = buildJsonObject {
    put("provider", model.provider)
    put("modelId", model.modelId)
}

fun modelJson(model: AvailableModel): JsonObject = buildJsonObject {
    put("provider", model.provider)
    put("modelId", model.modelId)
    put("name", model.name)
}

fun contextJson(context: ProviderContext): JsonObject = buildJsonObject {
    put("cwd", context.cwd)
    put("model", context.model?.let(::modelRefJson) ?: JsonNull)
}

fun catalogJson(catalog: ProviderCatalog): JsonObject = buildJsonObject {
    put("providers", JsonArray(emptyList()))
    put("models", JsonArray(catalog.models.map(::modelJson)))
    put("defaultModel", catalog.defaultModel?.let(::modelRefJson) ?: JsonNull)
    put("displayModels", JsonArray(catalog.displayModels.map(::modelJson)))
    put("providerMatches", JsonArray(catalog.providerMatches.map(::JsonPrimitive)))
    put("scope", catalog.scope)
    put("hasScopes", catalog.hasScopes)
    put("diagnostics", JsonArray(catalog.diagnostics.map(::JsonPrimitive)))
    put("refreshing", catalog.refreshing)
    catalog.refreshError?.let { put("refreshError", it) }
    catalog.selectionError?.let { put("selectionError", it) }
    catalog.connectedDraftId?.let { put("connectedDraftId", it) }
}

fun promptJson(id: String, prompt: AuthPrompt): JsonObject = buildJsonObject {
    put("id", id)
    when (prompt) {
        is AuthPrompt.Select -> {
            put("type", "select")
            put("message", prompt.message)
            put("options", JsonArray(prompt.options.map { buildJsonObject { put("id", it.id); put("label", it.label) } }))
        }
        is AuthPrompt.Input -> {
            put(
                "type",
                when (prompt.kind) {
                    AuthInputKind.Secret -> "secret"
                    AuthInputKind.ManualCode -> "manual_code"
                    AuthInputKind.Text -> "text"
                },
            )
            put("message", prompt.message)
            prompt.placeholder?.let { put("placeholder", it) }
            put("options", JsonArray(emptyList()))
        }
    }
}

class ProviderHostTransport : Closeable {
    private val nextKey = AtomicLong(0L)
    @Volatile private var loginId: String? = null
    private val events = Channel<JsonObject>(Channel.UNLIMITED)
    private val commandChannel = Channel<JsonObject>(Channel.UNLIMITED)
    val closed = CompletableDeferred<Unit>()
    val commands = LinkedBlockingQueue<JsonObject>()
    var onCommand: (JsonObject) -> Unit = {}

    fun connection(host: AgentHostGateway, owner: String): Result<HostSessionKey, String> {
        val id = HostSessionKey(nextKey.incrementAndGet())
        every { host.events(id) } returns events.receiveAsFlow().map { Result.Success(hostEventEnvelope(it)) }
        every { host.send(id, any()) } answers {
            val command = secondArg<HostCommand<*>>().toJsonObject()
            if (command["type"]?.jsonPrimitive?.content == "login") loginId = command.getValue("id").jsonPrimitive.content
            commands.add(command)
            check(commandChannel.trySend(command).isSuccess)
            onCommand(command)
            Result.Success(Unit)
        }
        every { host.closeSession(id) } answers {
            if (closed.complete(Unit)) {
                end()
            }
        }
        coEvery { host.awaitClosed(id) } coAnswers { closed.await(); Result.Success(Unit) }
        return Result.Success(id)
    }

    suspend fun command(): JsonObject = withTimeout(5_000) {
        val next = commandChannel.receive()
        commands.poll()
        next
    }

    fun respond(command: JsonObject, catalog: ProviderCatalog) = event(buildJsonObject {
        put("type", "response")
        put("id", command.getValue("id").jsonPrimitive.content)
        put("success", true)
        put("data", catalogJson(catalog))
    })

    fun prompt(id: String, prompt: AuthPrompt) = event(buildJsonObject {
        put("type", "auth_prompt")
        put("prompt", promptJson(id, prompt))
    })

    fun event(value: JsonObject) {
        val tagged = if (value["type"]?.jsonPrimitive?.content?.startsWith("auth_") == true && "requestId" !in value)
            JsonObject(value + ("requestId" to JsonPrimitive(requireNotNull(loginId)))) else value
        check(events.trySend(tagged).isSuccess)
    }

    fun end() = events.close()

    override fun close() { end() }
}
