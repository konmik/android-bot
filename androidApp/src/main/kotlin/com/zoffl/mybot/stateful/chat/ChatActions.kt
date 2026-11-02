package com.zoffl.mybot.stateful.chat

interface ChatActions {
    fun send(prompt: ChatPrompt): Boolean
    fun acceptsImages(): Boolean
    fun loadOlder()
}

fun ChatActions(send: (String) -> Unit, sendImages: SendChatImages?, loadOlder: () -> Unit): ChatActions {
    val sendText = send
    val sendAttachments = sendImages
    val loadHistory = loadOlder
    return object : ChatActions {
        override fun send(prompt: ChatPrompt): Boolean = sendAttachments?.invoke(prompt.text, prompt.images)
            ?: run { sendText(prompt.text); true }
        override fun acceptsImages(): Boolean = sendAttachments != null
        override fun loadOlder() = loadHistory()
    }
}
