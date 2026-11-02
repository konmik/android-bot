package com.zoffl.mybot.stateful.chat

fun interface SendChatImages {
    suspend operator fun invoke(prompt: String, images: List<ChatImage>): Boolean
}
