package com.zoffl.mybot.features.pi

import org.junit.Assert.assertEquals
import org.junit.Test

class PromptTest {
    @Test
    fun promptsPreserveNewlinesAndQuotes() {
        val text = "Say \"hello\"\nthen continue"
        val command = promptCommand("chat-1", text)
        assertEquals("chat-1", command.getString("id"))
        assertEquals("prompt", command.getString("type"))
        assertEquals(text, command.getString("message"))
    }
}
