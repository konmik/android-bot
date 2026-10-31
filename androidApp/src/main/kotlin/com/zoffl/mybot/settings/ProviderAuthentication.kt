package com.zoffl.mybot.settings

import com.zoffl.mybot.serialization.appJson
import kotlinx.serialization.json.*

fun ProviderAuthState.receive(event: JsonObject): ProviderAuthState = when (event["type"]?.jsonPrimitive?.content) {
    "auth_prompt" -> if (running) copy(prompt = appJson.decodeFromJsonElement(event.getValue("prompt"))) else this
    "auth_prompt_closed" -> if (prompt?.id == event.getValue("promptId").jsonPrimitive.content) copy(prompt = null) else this
    "auth_event" -> {
        val notification = event.getValue("event").jsonObject
        if (running) copy(
            message = notification["message"]?.jsonPrimitive?.content ?: notification["instructions"]?.jsonPrimitive?.content,
            url = notification["url"]?.jsonPrimitive?.content ?: notification["verificationUri"]?.jsonPrimitive?.content ?: notification["links"]?.jsonArray?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.content ?: url,
            eventType = notification["type"]?.jsonPrimitive?.content?.takeIf { type -> type == "auth_url" || type == "device_code" } ?: eventType,
            userCode = notification["userCode"]?.jsonPrimitive?.content ?: userCode,
        ) else this
    }
    else -> this
}
