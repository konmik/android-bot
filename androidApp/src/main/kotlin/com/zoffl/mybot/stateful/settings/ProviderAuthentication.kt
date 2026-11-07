package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.primitive
import kotlinx.serialization.json.*
import com.zoffl.mybot.gateway.settings.ProviderAuthState

fun ProviderAuthState.receive(event: JsonObject): ProviderAuthState = when (event.primitive("type")?.content) {
    "auth_prompt" -> if (running) copy(prompt = appJson.decodeFromJsonElement(event.getValue("prompt")), submission = null, error = null) else this
    "auth_prompt_closed" -> if (prompt?.id == event.getValue("promptId").jsonPrimitive.content) copy(prompt = null, submission = null) else this
    "auth_event" -> {
        val notification = event.getValue("event").jsonObject
        if (running) copy(
            message = notification.primitive("message")?.content ?: notification.primitive("instructions")?.content,
            url = notification.authenticationUrl() ?: url,
            eventType = notification.primitive("type")?.content?.takeIf { type -> type == "auth_url" || type == "device_code" } ?: eventType,
            userCode = notification.primitive("userCode")?.content ?: userCode,
        ) else this
    }
    else -> this
}

private fun JsonObject.authenticationUrl(): String? =
    primitive("url")?.content
        ?: primitive("verificationUri")?.content
        ?: get("links")?.let { links ->
            links.jsonArray.firstOrNull()?.let { link ->
                link.jsonObject.primitive("url")?.content
            }
        }
