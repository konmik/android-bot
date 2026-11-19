package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.stateful.chat.ChatItem
import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatRole

data class ChatTurn(val key: String, val rows: List<ChatItem>)

fun chatTurns(messages: List<ChatMessage>, items: List<ChatItem>, historyBoundaryRowKey: String?): List<ChatTurn> {
    val userMessageKeys = messages.mapIndexedNotNull { index, message ->
        if (message.role == ChatRole.User) message.id?.let { "message:$it" } ?: "local:$index" else null
    }.toSet()
    val turns = mutableListOf<ChatTurn>()
    var rows = mutableListOf<ChatItem>()
    var previousUserMessageKey: String? = null
    for (item in items) {
        val messageKey = item.key.substringBeforeLast(':').substringBeforeLast(':')
        val startsUserTurn = messageKey in userMessageKeys && messageKey != previousUserMessageKey
        if (startsUserTurn || item.key == historyBoundaryRowKey) {
            if (rows.isNotEmpty()) turns.add(ChatTurn(rows.first().key, rows))
            rows = mutableListOf()
            if (startsUserTurn) previousUserMessageKey = messageKey
        }
        rows.add(item)
    }
    if (rows.isNotEmpty()) turns.add(ChatTurn(rows.first().key, rows))
    return turns
}
