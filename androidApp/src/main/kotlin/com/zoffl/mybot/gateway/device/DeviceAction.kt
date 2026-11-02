package com.zoffl.mybot.gateway.device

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
