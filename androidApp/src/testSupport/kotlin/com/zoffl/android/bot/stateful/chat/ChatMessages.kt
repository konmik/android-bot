package com.zoffl.android.bot.stateful.chat

import com.zoffl.android.bot.gateway.runtime.ChatContent
import com.zoffl.android.bot.gateway.runtime.ChatMessage
import com.zoffl.android.bot.gateway.runtime.ChatRole

fun ChatMessage(role: ChatRole, text: String): ChatMessage =
    ChatMessage(role, listOf(ChatContent.Text(text)))
