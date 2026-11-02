package com.zoffl.mybot.stateful.chat

class ChatActions(send: suspend (String) -> Unit, sendImages: SendChatImages?, loadOlder: suspend () -> Unit) {
    private val sendText = send
    private val sendAttachments = sendImages
    private val loadHistory = loadOlder

    suspend fun send(prompt: ChatPrompt): Boolean = sendAttachments?.invoke(prompt.text, prompt.images)
        ?: run { sendText(prompt.text); true }

    fun acceptsImages(): Boolean = sendAttachments != null

    suspend fun loadOlder() = loadHistory()
}
