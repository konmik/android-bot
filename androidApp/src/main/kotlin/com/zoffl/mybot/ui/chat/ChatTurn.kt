package com.zoffl.mybot.ui.chat

data class ChatTurn(val key: String, val rows: List<ChatTimelineItem>)

fun chatMessageKey(item: ChatTimelineItem): String =
    item.key.substringBeforeLast(':').substringBeforeLast(':')

fun chatTurns(items: List<ChatTimelineItem>, userMessageKeys: Set<String>): List<ChatTurn> {
    val turns = mutableListOf<ChatTurn>()
    var rows = mutableListOf<ChatTimelineItem>()
    var previousUserMessageKey: String? = null
    for (item in items) {
        val messageKey = chatMessageKey(item)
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
