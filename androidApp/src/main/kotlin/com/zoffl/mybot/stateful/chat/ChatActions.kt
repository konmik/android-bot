package com.zoffl.mybot.stateful.chat

interface ChatActions {
    suspend fun send(prompt: ChatPrompt): Boolean
    fun acceptsImages(): Boolean
    suspend fun loadOlder()
}

fun ChatActions(send: suspend (String) -> Unit, sendImages: SendChatImages?, loadOlder: suspend () -> Unit): ChatActions {
    val sendText = send
    val sendAttachments = sendImages
    val loadHistory = loadOlder
    return object : ChatActions {
        override suspend fun send(prompt: ChatPrompt): Boolean = sendAttachments?.invoke(prompt.text, prompt.images)
            ?: run { sendText(prompt.text); true }
        override fun acceptsImages(): Boolean = sendAttachments != null
        override suspend fun loadOlder() = loadHistory()
    }
}
