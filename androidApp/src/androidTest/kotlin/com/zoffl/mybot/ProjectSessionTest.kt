package com.zoffl.mybot

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ConversationSession
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectSessionTest {
    @Test
    fun resumesTheRequestedProjectSessionAndStartsEmptyAfterClear() = runBlocking {
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val id = UUID.randomUUID().toString()
        val emptyId = UUID.randomUUID().toString()
        val directory = File(application.filesDir, "linux/data/projects/project-$id").canonicalFile.apply { mkdirs() }
        try {
            val original = ConversationSession(application, directory, id)
            try {
                val ready = withTimeout(60_000) { original.state.first { it.phase != ChatPhase.Starting } }
                assertEquals(ready.error, ChatPhase.Ready, ready.phase)
                assertTrue(original.send("Saved project conversation"))
                val saved = withTimeout(60_000) {
                    original.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed }
                }
                assertEquals(saved.error, ChatPhase.Ready, saved.phase)
                assertEquals(listOf("Saved project conversation"), saved.messages.filter { it.role == ChatRole.User }.map { it.text })
            } finally {
                original.close()
            }
            suspend fun history(sessionId: String): List<String> {
                val session = ConversationSession(application, directory, sessionId)
                try {
                    val state = withTimeout(60_000) { session.state.first { it.phase != ChatPhase.Starting } }
                    assertEquals(state.error, ChatPhase.Ready, state.phase)
                    return state.messages.filter { it.role == ChatRole.User }.map { it.text }
                } finally {
                    session.close()
                }
            }
            assertEquals(listOf("Saved project conversation"), history(id))
            assertEquals(emptyList<String>(), history(emptyId))
            assertEquals(listOf("Saved project conversation"), history(id))
        } finally {
            directory.deleteRecursively()
            File(application.filesDir, "linux/data/sessions/$id").deleteRecursively()
            File(application.filesDir, "linux/data/sessions/$emptyId").deleteRecursively()
        }
    }
}
