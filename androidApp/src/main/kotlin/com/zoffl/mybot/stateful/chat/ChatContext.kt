package com.zoffl.mybot.stateful.chat

import kotlinx.coroutines.flow.StateFlow

interface ChatContext {
    val state: StateFlow<ChatState>
}
