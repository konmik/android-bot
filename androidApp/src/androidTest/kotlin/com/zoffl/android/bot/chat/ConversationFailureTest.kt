package com.zoffl.android.bot.chat

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.fixtures.conversationSession
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.runtime.agentEnvironment
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.ConversationOrigin
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.context.GlobalContext

class ConversationFailureTest {
    @Test
    fun failedStartupRejectsPromptsAndHistoryRequestsAndCanBeClosedRepeatedly() = runBlocking {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "conversation-failure-${UUID.randomUUID()}").apply { mkdirs() }
        val application = mockk<Application>().apply {
            every { filesDir } answers { directory }
        }
        val session = conversationSession(ConversationOrigin.OpenChat, GlobalContext.get().get<AndroidDeviceControl>(), agentEnvironment(application), ioDispatcher = Dispatchers.IO, savedId = "invalid")
        try {
            session.open().assertSuccess()
            val failed = withTimeout(5000) { session.state.first { it.chat is ChatState.Failed } }.chat as ChatState.Failed
            assertFalse(failed.message.isBlank())
            assertTrue(failed.data.messages.isEmpty())
            assertFalse(File(directory, "linux").exists())
            session.retire().assertSuccess()
            session.send(ChatPrompt("A prompt after closure", emptyList())).assertFailure()
            session.loadOlder().assertFailure()
            assertEquals(failed, session.state.value.chat)
        } finally {
            session.retire()
            directory.deleteRecursively()
        }
    }
}
