package com.zoffl.mybot.settings

import com.zoffl.mybot.serialization.appJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.*

class ProviderAuthentication {
    private val mutableState = MutableStateFlow(ProviderAuthState())
    val state = mutableState.asStateFlow()

    fun begin(expected: Long) {
        ensureCurrent(expected)
        mutableState.update { ProviderAuthState(generation = it.generation, running = true) }
    }
    fun ensureCurrent(expected: Long) {
        if (state.value.generation != expected) throw CancellationException("Authentication cancelled.")
    }
    fun cancel() { mutableState.update { it.copy(generation = it.generation + 1) } }
    fun finish() { mutableState.update { ProviderAuthState(generation = it.generation) } }
    fun disconnected() { mutableState.update { it.copy(running = false, prompt = null) } }
    fun submitted(promptId: String): Boolean {
        if (mutableState.value.prompt?.id != promptId) return false
        mutableState.update { it.copy(prompt = null, message = "Submitting response...") }
        return true
    }
    fun receive(event: JsonObject) {
        when (event["type"]?.jsonPrimitive?.content) {
            "auth_prompt" -> mutableState.update { if (it.running) it.copy(prompt = appJson.decodeFromJsonElement(event.getValue("prompt"))) else it }
            "auth_prompt_closed" -> {
                val promptId = event.getValue("promptId").jsonPrimitive.content
                mutableState.update { if (it.prompt?.id == promptId) it.copy(prompt = null) else it }
            }
            "auth_event" -> {
                val notification = event.getValue("event").jsonObject
                mutableState.update { if (it.running) it.copy(
                    message = notification["message"]?.jsonPrimitive?.content ?: notification["instructions"]?.jsonPrimitive?.content,
                    url = notification["url"]?.jsonPrimitive?.content ?: notification["verificationUri"]?.jsonPrimitive?.content ?: notification["links"]?.jsonArray?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.content ?: it.url,
                    eventType = notification["type"]?.jsonPrimitive?.content?.takeIf { type -> type == "auth_url" || type == "device_code" } ?: it.eventType,
                    userCode = notification["userCode"]?.jsonPrimitive?.content ?: it.userCode,
                ) else it }
            }
        }
    }
}
