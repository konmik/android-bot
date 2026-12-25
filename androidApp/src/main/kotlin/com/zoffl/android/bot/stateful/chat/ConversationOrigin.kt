package com.zoffl.android.bot.stateful.chat

import com.zoffl.android.bot.gateway.device.DisplayPolicy

enum class ConversationOrigin(val displayPolicy: DisplayPolicy) {
    OpenChat(DisplayPolicy.PhysicalAllowed),
    Bot(DisplayPolicy.VirtualOnly),
    Scheduled(DisplayPolicy.VirtualOnly),
}
