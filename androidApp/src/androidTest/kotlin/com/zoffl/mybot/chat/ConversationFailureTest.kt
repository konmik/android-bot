package com.zoffl.mybot.chat

import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.fixtures.conversationSession

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers

import com.zoffl.mybot.result.assertSuccess
import android.app.Application
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import org.koin.core.context.GlobalContext
import com.zoffl.mybot.runtime.agentEnvironment
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ConversationOrigin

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
            session.send("A prompt before startup").assertFailure()
            val failed = withTimeout(5000) { session.state.first { it.chat.phase == ChatPhase.Failed } }.chat
            assertFalse(failed.error.isNullOrBlank())
            assertTrue(failed.messages.isEmpty())
            session.send("A prompt after failure").assertFailure()
            session.loadOlder()
            assertEquals(failed, session.state.value.chat)
            assertFalse(File(directory, "linux").exists())
            session.close()
            session.close()
            session.awaitClosed().assertSuccess()
            session.send("A prompt after closure").assertFailure()
            assertEquals(failed, session.state.value.chat)
        } finally {
            session.close()
            directory.deleteRecursively()
        }
    }
}
