package com.zoffl.mybot.chat

fun interface SendChatImages {
    operator fun invoke(prompt: String, images: List<ChatImage>): Boolean
}
