package com.zoffl.mybot.chat

import com.zoffl.mybot.fixtures.conversationSession

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.gateway.runtime.AgentConnection
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers

import com.zoffl.mybot.util.assertSuccess
import android.app.Application
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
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
import com.zoffl.mybot.stateful.chat.ConversationSession

class ConversationFailureTest {
    @Test
    fun failedStartupRejectsPromptsAndHistoryRequestsAndCanBeClosedRepeatedly() = runBlocking {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "conversation-failure-${UUID.randomUUID()}").apply { mkdirs() }
        val application = mockk<Application>().apply {
            every { filesDir } answers { directory }
        }
        val session = conversationSession(ConversationOrigin.OpenChat, GlobalContext.get().get<AndroidDeviceControl>(), GlobalContext.get().get<AgentRuntimeReservations>(), ioDispatcher = Dispatchers.IO, openConnection = mockk<suspend (String) -> Result<AgentConnection, String>> { coEvery { this@mockk.invoke(any()) } coAnswers { val owner = firstArg<String>();  agentEnvironment(application).open(null, "invalid", owner) } })
        try {
            assertFalse(session.send("A prompt before startup"))
            val failed = withTimeout(5000) { session.state.first { it.chat.phase == ChatPhase.Failed } }.chat
            assertFalse(failed.error.isNullOrBlank())
            assertTrue(failed.messages.isEmpty())
            assertFalse(session.send("A prompt after failure"))
            session.loadOlder()
            assertEquals(failed, session.state.value.chat)
            assertFalse(File(directory, "linux").exists())
            session.close()
            session.close()
            session.awaitClosed("invalid").assertSuccess()
            assertFalse(session.send("A prompt after closure"))
            assertEquals(failed, session.state.value.chat)
        } finally {
            session.close()
            directory.deleteRecursively()
        }
    }
}
