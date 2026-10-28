package com.zoffl.mybot.chat

internal data class ChatActions(
    val send: (String) -> Unit,
    val sendImages: SendChatImages?,
    val loadOlder: () -> Unit,
)
