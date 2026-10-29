package com.zoffl.mybot.chat

data class ChatActions(
    val send: (String) -> Unit,
    val sendImages: SendChatImages?,
    val loadOlder: () -> Unit,
)
