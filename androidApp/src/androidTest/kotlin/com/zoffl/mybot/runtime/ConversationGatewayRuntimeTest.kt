package com.zoffl.mybot.runtime

import androidx.test.filters.LargeTest
import com.zoffl.mybot.fixtures.conversationSession
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.context.GlobalContext

@LargeTest
class ConversationGatewayRuntimeTest {
    @Test
    fun nativeHistoryLoadsAndClearCompletesBeforeConversationCloses() = runBlocking {
        val dependencies = GlobalContext.get()
        val host = dependencies.get<AgentHostGateway>()
        val storage = dependencies.get<AgentStorage>()
        val id = UUID.randomUUID().toString()
        val retention = host.retain().assertSuccess()
        val session = conversationSession(
            deviceControl = dependencies.get<AndroidDeviceControl>(),
            host = host,
            ioDispatcher = Dispatchers.IO,
            savedId = id,
        )
        try {
            withTimeout(30_000) {
                val loaded = session.state.first { it.chat.phase == ChatPhase.Ready || it.terminal }
                assertEquals(ChatPhase.Ready, loaded.chat.phase)
                assertTrue(loaded.chat.messages.isEmpty())
                session.awaitControl(session.requestControl(ChatControl.Clear).assertSuccess()).assertSuccess()
                val cleared = session.state.first { it.chat.pendingControl == null }
                assertEquals(ChatPhase.Ready, cleared.chat.phase)
                assertNull(cleared.controlId)
                assertTrue(cleared.chat.messages.isEmpty())
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    session.close()
                    session.awaitClosed().assertSuccess()
                } finally {
                    host.release(retention)
                    File(storage.sessions, id).deleteRecursively()
                }
            }
        }
    }
}
