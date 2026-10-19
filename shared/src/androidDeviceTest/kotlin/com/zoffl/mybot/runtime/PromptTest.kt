package com.zoffl.mybot.runtime

import com.zoffl.mybot.serialization.appJson
import kotlinx.serialization.encodeToString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class PromptTest {
    @Test
    fun promptsPreserveNewlinesAndQuotes() {
        val text = "Say \"hello\"\nthen continue"
        val command = JSONObject(appJson.encodeToString(promptCommand("chat-1", text)))
        assertEquals("chat-1", command.getString("id"))
        assertEquals("prompt", command.getString("type"))
        assertEquals(text, command.getString("message"))
    }
}
