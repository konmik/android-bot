package com.zoffl.mybot.chat

import android.app.Application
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

class ConversationFailureTest {
    @Test
    fun failedStartupRejectsPromptsAndHistoryRequestsAndCanBeClosedRepeatedly() = runBlocking {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "conversation-failure-${UUID.randomUUID()}").apply { mkdirs() }
        val application = object : Application() {
            override fun getFilesDir() = directory
        }
        val session = ConversationSession(application, sessionId = "invalid", origin = ConversationOrigin.OpenChat)
        try {
            assertFalse(session.send("A prompt before startup"))
            val failed = withTimeout(5000) { session.state.first { it.phase == ChatPhase.Failed } }
            assertFalse(failed.error.isNullOrBlank())
            assertTrue(failed.messages.isEmpty())
            assertFalse(session.send("A prompt after failure"))
            session.loadOlder()
            assertEquals(failed, session.state.value)
            assertFalse(File(directory, "linux").exists())
            session.close()
            session.close()
            session.awaitClosed("invalid")
            assertFalse(session.send("A prompt after closure"))
            assertEquals(failed, session.state.value)
        } finally {
            session.close()
            directory.deleteRecursively()
        }
    }
}
