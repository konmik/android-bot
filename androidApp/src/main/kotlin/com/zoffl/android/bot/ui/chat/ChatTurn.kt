package com.zoffl.android.bot.ui.chat

data class ChatTurn(val key: String, val rows: List<ChatTimelineItem>)

fun chatMessageKey(item: ChatTimelineItem): String =
    item.key.substringBeforeLast(':').substringBeforeLast(':')

fun chatTurns(items: List<ChatTimelineItem>, userMessageKeys: Set<String>): List<ChatTurn> {
    val turns = mutableListOf<ChatTurn>()
    var rows = mutableListOf<ChatTimelineItem>()
    var previousUserMessageKey: String? = null
    for (item in items) {
        val messageKey = chatMessageKey(item)
        if (startsNewChatTurn(messageKey, userMessageKeys, previousUserMessageKey)) {
            flushChatTurn(turns, rows)
            rows = mutableListOf()
            previousUserMessageKey = messageKey
        }
        rows.add(item)
    }
    flushChatTurn(turns, rows)
    return turns
}

private fun startsNewChatTurn(
    messageKey: String,
    userMessageKeys: Set<String>,
    previousUserMessageKey: String?,
): Boolean {
    if (messageKey !in userMessageKeys) return false
    return isDifferentKey(messageKey, previousUserMessageKey)
}

private fun isDifferentKey(messageKey: String, previousUserMessageKey: String?): Boolean =
    messageKey != previousUserMessageKey

private fun flushChatTurn(turns: MutableList<ChatTurn>, rows: List<ChatTimelineItem>) {
    if (rows.isNotEmpty()) turns.add(ChatTurn(rows.first().key, rows))
}
