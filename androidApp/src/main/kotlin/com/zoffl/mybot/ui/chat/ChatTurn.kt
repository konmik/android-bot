package com.zoffl.mybot.ui.chat

data class ChatTurn(val key: String, val rows: List<ChatTimelineItem>)

val ChatTimelineItem.messageKey: String
    get() = key.substringBeforeLast(':').substringBeforeLast(':')

fun chatTurns(items: List<ChatTimelineItem>, userMessageKeys: Set<String>): List<ChatTurn> {
    val turns = mutableListOf<ChatTurn>()
    var rows = mutableListOf<ChatTimelineItem>()
    var previousUserMessageKey: String? = null
    for (item in items) {
        val messageKey = item.messageKey
        if (messageKey in userMessageKeys && messageKey != previousUserMessageKey) {
            if (rows.isNotEmpty()) turns.add(ChatTurn(rows.first().key, rows))
            rows = mutableListOf()
            previousUserMessageKey = messageKey
        }
        rows.add(item)
    }
    if (rows.isNotEmpty()) turns.add(ChatTurn(rows.first().key, rows))
    return turns
}
