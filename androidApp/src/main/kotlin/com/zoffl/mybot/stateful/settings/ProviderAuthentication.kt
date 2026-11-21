package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderAuthUpdate

fun ProviderAuthState.receive(event: ProviderAuthUpdate): ProviderAuthState = when (event) {
    is ProviderAuthUpdate.Prompt -> if (running) copy(prompt = event.value, submission = null, error = null) else this
    is ProviderAuthUpdate.PromptClosed -> if (prompt?.id == event.id) copy(prompt = null, submission = null) else this
    is ProviderAuthUpdate.Progress -> if (running) copy(
        message = event.message,
        url = event.url ?: url,
        eventType = event.type?.takeIf { it == "auth_url" || it == "device_code" } ?: eventType,
        userCode = event.userCode ?: userCode,
    ) else this
}
