package com.zoffl.android.bot.gateway.settings

import com.zoffl.android.bot.gateway.runtime.HostCommand
import com.zoffl.android.bot.gateway.runtime.WireHostEventEnvelope
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import kotlinx.serialization.Serializable

sealed interface DecodedProviderHostEvent {
    data class Catalog(val value: ProviderCatalog) : DecodedProviderHostEvent
    data class Reply(val id: String, val result: Result<ProviderCatalog, String>) : DecodedProviderHostEvent
    data class Prompt(val requestId: String, val promptId: String, val value: AuthPrompt) : DecodedProviderHostEvent
    data class PromptClosed(val requestId: String, val promptId: String) : DecodedProviderHostEvent
    data class Progress(val requestId: String, val update: ProviderAuthUpdate.Progress) : DecodedProviderHostEvent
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
private data class WireLogoutProviderCommand(
    val id: String,
    val type: String,
    val context: ProviderContext,
    val provider: String,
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

fun encodeProviderCommand(id: String, type: String, context: ProviderContext): HostCommand<*> =
    HostCommand(WireProviderCommand.serializer(), WireProviderCommand(id, type, context))

fun encodeQueryCatalogCommand(id: String, context: ProviderContext, query: ProviderQuery): HostCommand<*> =
    HostCommand(WireQueryCatalogCommand.serializer(), WireQueryCatalogCommand(id, "query_catalog", context, query))

fun encodeSetDefaultCommand(id: String, context: ProviderContext, model: ModelRef): HostCommand<*> =
    HostCommand(WireSetDefaultCommand.serializer(), WireSetDefaultCommand(id, "set_default", context, model))

fun encodeSetEffortCommand(id: String, context: ProviderContext, model: ModelRef, level: String): HostCommand<*> =
    HostCommand(WireSetEffortCommand.serializer(), WireSetEffortCommand(id, "set_model_effort", context, model, level))

fun encodeLoginCommand(
    id: String,
    context: ProviderContext,
    provider: String,
    method: String,
    draftId: String?,
): HostCommand<*> = if (draftId == null) {
    HostCommand(WireLoginCommand.serializer(), WireLoginCommand(id, "login", context, provider, method))
} else {
    HostCommand(WireLoginDraftCommand.serializer(), WireLoginDraftCommand(id, "login", context, provider, method, draftId))
}

fun encodeDraftCommand(id: String, type: String, context: ProviderContext, draftId: String): HostCommand<*> =
    HostCommand(WireDraftCommand.serializer(), WireDraftCommand(id, type, context, draftId))

fun encodeLogoutProviderCommand(id: String, context: ProviderContext, provider: String): HostCommand<*> =
    HostCommand(WireLogoutProviderCommand.serializer(), WireLogoutProviderCommand(id, "logout_provider", context, provider))

fun encodeAuthResponseCommand(promptId: String, value: String): HostCommand<*> =
    HostCommand(WireAuthResponseCommand.serializer(), WireAuthResponseCommand("auth_response", promptId, value))

fun encodeCancelAuthCommand(requestId: String): HostCommand<*> =
    HostCommand(WireCancelAuthCommand.serializer(), WireCancelAuthCommand("cancel_auth", requestId))

fun decodeProviderHostEvent(frame: String): Result<DecodedProviderHostEvent?, String> =
    captureResult("Invalid provider settings event.") {
        val wire = appJson.decodeFromString<WireHostEventEnvelope<WireHostHeader>>(frame).event
        decodeSessionHostEvent(wire, frame) ?: decodeAuthHostEvent(wire, frame) ?: Result.Success(null)
    }.flatMap { it }

private fun decodeSessionHostEvent(wire: WireHostHeader, frame: String): Result<DecodedProviderHostEvent?, String>? = when (wire.type) {
    "fatal" -> decodeFatalHostEvent(wire)
    "catalog" -> decodeCatalogHostEvent(frame)
    "response" -> Result.Success(decodeResponse(wire, frame))
    else -> null
}

private fun decodeAuthHostEvent(wire: WireHostHeader, frame: String): Result<DecodedProviderHostEvent?, String>? = when (wire.type) {
    "auth_prompt" -> Result.Success(decodeAuthPrompt(wire, frame))
    "auth_prompt_closed" -> decodeAuthPromptClosed(wire)
    "auth_event" -> decodeAuthProgress(wire, frame)
    else -> null
}

private fun decodeFatalHostEvent(wire: WireHostHeader): Result<DecodedProviderHostEvent?, String> =
    Result.Failure(wire.error ?: "Provider settings stopped.")

private fun decodeCatalogHostEvent(frame: String): Result<DecodedProviderHostEvent?, String> {
    val data = appJson.decodeFromString<WireHostEventEnvelope<WireCatalogFrame>>(frame).event.data
        ?: return Result.Failure("Invalid provider settings event.")
    return Result.Success(DecodedProviderHostEvent.Catalog(data))
}

private fun decodeAuthPromptClosed(wire: WireHostHeader): Result<DecodedProviderHostEvent?, String> {
    val request = wire.requestId ?: return Result.Success(null)
    val promptId = wire.promptId ?: return Result.Failure("Invalid provider settings event.")
    return Result.Success(DecodedProviderHostEvent.PromptClosed(request, promptId))
}

private fun decodeResponse(wire: WireHostHeader, frame: String): DecodedProviderHostEvent.Reply? {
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
    return DecodedProviderHostEvent.Reply(id, result)
}

private fun decodeAuthPrompt(wire: WireHostHeader, frame: String): DecodedProviderHostEvent.Prompt? {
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

private fun buildAuthPrompt(request: String, prompt: WireAuthPromptPayload): DecodedProviderHostEvent.Prompt? {
    val id = prompt.id ?: return null
    val kind = prompt.type ?: return null
    val message = prompt.message ?: return null
    return DecodedProviderHostEvent.Prompt(request, id, parseAuthPromptKind(kind, message, prompt))
}

private fun parseAuthPromptKind(kind: String, message: String, prompt: WireAuthPromptPayload): AuthPrompt = when (kind) {
    "select" -> AuthPrompt.Select(message, parseAuthOptions(prompt.options))
    "secret" -> AuthPrompt.Input(AuthInputKind.Secret, message, prompt.placeholder)
    "manual_code" -> AuthPrompt.Input(AuthInputKind.ManualCode, message)
    else -> AuthPrompt.Input(AuthInputKind.Text, message, prompt.placeholder)
}

private fun parseAuthOptions(rawOptions: List<WireAuthOption>): List<AuthOption> =
    rawOptions.mapNotNull(::toAuthOption)

private fun toAuthOption(option: WireAuthOption): AuthOption? {
    val optionId = option.id ?: return null
    val label = option.label ?: return null
    return AuthOption(optionId, label)
}

private fun decodeAuthProgress(wire: WireHostHeader, frame: String): Result<DecodedProviderHostEvent?, String> {
    val request = wire.requestId ?: return Result.Success(null)
    val event = appJson.decodeFromString<WireHostEventEnvelope<WireAuthProgressFrame>>(frame).event.event
        ?: return Result.Failure("Invalid provider settings event.")
    val update = ProviderAuthUpdate.Progress(
        event.message ?: event.instructions,
        resolveProgressUrl(event),
        parseAuthLinkMode(event.type),
        event.userCode,
    )
    return Result.Success(DecodedProviderHostEvent.Progress(request, update))
}

private fun parseAuthLinkMode(type: String?): ProviderAuthLinkMode? = when (type) {
    "auth_url" -> ProviderAuthLinkMode.BrowserUrl
    "device_code" -> ProviderAuthLinkMode.DeviceCode
    else -> null
}

private fun resolveProgressUrl(event: WireAuthProgressEvent): String? =
    event.url ?: event.verificationUri ?: event.links.firstOrNull()?.url
