package com.zoffl.mybot.chat

import kotlinx.coroutines.flow.StateFlow

interface ChatContext {
    val state: StateFlow<ChatState>
}
