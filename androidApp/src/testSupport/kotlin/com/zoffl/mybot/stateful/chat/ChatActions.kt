package com.zoffl.mybot.stateful.chat

class ChatActions(
    private val send: suspend (String) -> Unit,
    private val sendImages: SendChatImages?,
    private val loadOlder: suspend () -> Unit,
) {

    suspend fun send(prompt: ChatPrompt): Boolean = sendImages?.invoke(prompt.text, prompt.images)
        ?: run { send.invoke(prompt.text); true }

    fun acceptsImages(): Boolean = sendImages != null

    suspend fun loadOlder() = loadOlder.invoke()
}
