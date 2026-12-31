package com.zoffl.android.bot.runtime

import androidx.test.filters.LargeTest
import com.zoffl.android.bot.fixtures.conversationSession
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.testDeviceSocketGateway
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.context.GlobalContext
import com.zoffl.android.bot.stateful.chat.data

@LargeTest
class ConversationGatewayRuntimeTest {
    @Test
    fun nativeHistoryLoadsAndClearCompletesBeforeConversationCloses() = runBlocking {
        val dependencies = GlobalContext.get()
        val host = dependencies.get<AgentHostGateway>()
        val storage = dependencies.get<AgentStorage>()
        val id = UUID.randomUUID().toString()
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        val retention = try {
            host.retain().assertSuccess()
        } catch (error: Throwable) {
            testDeviceSocketGateway().release(socketRetention)
            throw error
        }
        val session = conversationSession(
            deviceControl = dependencies.get<AndroidDeviceControl>(),
            host = host,
            ioDispatcher = Dispatchers.IO,
            savedId = id,
        )
        try {
            withTimeout(30_000) {
                session.open().assertSuccess()
                val loaded = session.state.first { it.chat is ChatState.Ready || it.chat is ChatState.Failed }
                assertTrue(loaded.chat is ChatState.Ready)
                assertTrue(loaded.chat.data.messages.isEmpty())
                session.clear().assertSuccess()
                val cleared = session.state.first { it.chat !is ChatState.Clearing }
                assertTrue(cleared.chat is ChatState.Ready)
                assertTrue(cleared.chat.data.messages.isEmpty())
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    session.retire().assertSuccess()
                } finally {
                    host.release(retention)
                    testDeviceSocketGateway().release(socketRetention)
                    File(storage.sessionsDirectory(), id).deleteRecursively()
                }
            }
        }
    }
}
