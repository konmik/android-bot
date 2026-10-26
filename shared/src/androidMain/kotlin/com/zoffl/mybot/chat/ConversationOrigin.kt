package com.zoffl.mybot.chat

import com.zoffl.mybot.device.DisplayPolicy

enum class ConversationOrigin(val displayPolicy: DisplayPolicy) {
    OpenChat(DisplayPolicy.PhysicalAllowed),
    Bot(DisplayPolicy.VirtualOnly),
    Scheduled(DisplayPolicy.VirtualOnly),
}
