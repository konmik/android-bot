package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.device.DisplayPolicy

enum class ConversationOrigin(val displayPolicy: DisplayPolicy) {
    OpenChat(DisplayPolicy.PhysicalAllowed),
    Bot(DisplayPolicy.VirtualOnly),
    Scheduled(DisplayPolicy.VirtualOnly),
}
