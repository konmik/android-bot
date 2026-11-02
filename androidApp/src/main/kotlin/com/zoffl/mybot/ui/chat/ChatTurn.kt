package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.stateful.chat.ChatItem
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.ChatState

data class ChatTurn(val key: String, val rows: List<ChatItem>)

fun chatTurns(state: ChatState, historyBoundary: String?): List<ChatTurn> {
    val userMessages = state.messages.mapIndexedNotNull { index, message ->
        if (message.role == ChatRole.User) message.id?.let { "message:$it" } ?: "local:$index" else null
    }.toSet()
    val turns = mutableListOf<ChatTurn>()
    var rows = mutableListOf<ChatItem>()
    var userMessage: String? = null
    for (item in state.items) {
        val messageKey = item.key.substringBeforeLast(':').substringBeforeLast(':')
        val startsUserTurn = messageKey in userMessages && messageKey != userMessage
        if (startsUserTurn || item.key == historyBoundary) {
            if (rows.isNotEmpty()) turns.add(ChatTurn(rows.first().key, rows))
            rows = mutableListOf()
            if (startsUserTurn) userMessage = messageKey
        }
        rows.add(item)
    }
    if (rows.isNotEmpty()) turns.add(ChatTurn(rows.first().key, rows))
    return turns
}
