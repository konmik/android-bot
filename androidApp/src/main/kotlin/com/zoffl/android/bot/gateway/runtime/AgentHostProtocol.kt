package com.zoffl.android.bot.gateway.runtime

import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable

data class HostSessionKey(val value: Long)
data class HostRetentionId(val value: Long)

class HostCommand<T>(val serializer: KSerializer<T>, val value: T) {
    fun encodePayload(): String = appJson.encodeToString(serializer, value)

    fun encodeEnvelope(sessionId: String): String = appJson.encodeToString(
        WireHostCommandEnvelope.serializer(serializer),
        WireHostCommandEnvelope(sessionId = sessionId, command = value),
    )
}

@Serializable
data class WireHostEventEnvelope<T>(val sessionId: String = "", val event: T)

data class HostEventFrame(val sessionId: String, val type: String?, val error: String?)

@Serializable
private data class WireHostEventHeader(val type: String? = null, val error: String? = null)

@Serializable
private data class WireHostOpenCommand(
    val type: String = "open",
    val sessionId: String,
    val cwd: String,
    val settings: Boolean,
    val deviceOwner: String,
    val displayPolicy: String,
)

@Serializable
private data class WireHostCloseCommand(
    val type: String = "close",
    val sessionId: String,
)

@Serializable
private data class WireHostCommandEnvelope<T>(
    val type: String = "command",
    val sessionId: String,
    val command: T,
)

fun encodeHostOpenCommand(
    sessionId: String,
    cwd: String,
    owner: String,
    displayPolicy: DisplayPolicy,
    settings: Boolean,
): String = appJson.encodeToString(
    WireHostOpenCommand(
        sessionId = sessionId,
        cwd = cwd,
        settings = settings,
        deviceOwner = owner,
        displayPolicy = displayPolicy.name,
    ),
)

fun encodeHostCloseCommand(sessionId: String): String =
    appJson.encodeToString(WireHostCloseCommand(sessionId = sessionId))

fun decodeHostEventFrame(line: String): Result<HostEventFrame, String> {
    val frameResult = captureResult("Invalid agent host response.") {
        appJson.decodeFromString<WireHostEventEnvelope<WireHostEventHeader>>(line)
    }
    if (frameResult is Result.Failure) return frameResult
    val frame = (frameResult as Result.Success).value
    if (frame.sessionId.isEmpty()) return Result.Failure("Invalid agent host response.")
    return Result.Success(HostEventFrame(frame.sessionId, frame.event.type, frame.event.error))
}

fun formatHostFailure(message: String?, diagnostics: String): String? {
    if (message == null) return null
    return if (diagnostics.isBlank()) message else "$message\n${diagnostics.trim()}"
}

fun defaultHostFatalMessage(settings: Boolean): String =
    if (settings) "Provider settings stopped." else "The agent session stopped."
