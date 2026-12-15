package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.runtime.ChatContent
import com.zoffl.mybot.gateway.runtime.ChatMessage
import com.zoffl.mybot.gateway.runtime.ChatRole

fun ChatMessage(role: ChatRole, text: String): ChatMessage =
    ChatMessage(role, listOf(ChatContent.Text(text)))
