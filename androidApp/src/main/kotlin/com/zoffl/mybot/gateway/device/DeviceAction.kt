package com.zoffl.mybot.gateway.device

import kotlinx.serialization.json.JsonObject

enum class DeviceAction(val command: String) {
    Intent("intent"),
    Screenshot("screenshot"),
    Tap("tap"),
    LongPress("long-press"),
    Swipe("swipe"),
    Type("type"),
    EditorAction("editor-action"),
    Press("press"),
    Wait("wait"),
}

data class DeviceCommand(val action: DeviceAction, val args: JsonObject, val timeoutMs: Long = 10_000)
