package com.zoffl.mybot.stateful.chat

fun ChatMessage(role: ChatRole, text: String): ChatMessage =
    ChatMessage(role, listOf(ChatContent.Text(text)))
