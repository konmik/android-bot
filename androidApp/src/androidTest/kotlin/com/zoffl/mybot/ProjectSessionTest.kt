package com.zoffl.mybot

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ConversationSession
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectSessionTest {
    @Test
    fun resumesTheRequestedProjectSessionAndStartsEmptyAfterClear() = runBlocking {
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val id = UUID.randomUUID().toString()
        val directory = File(application.cacheDir, "project-$id").canonicalFile.apply { mkdirs() }
        val sessions = File(application.filesDir, "pi/sessions").apply { mkdirs() }
        val file = File(sessions, "project-test_$id.jsonl")
        val timestamp = Instant.now().toString()
        val header = JSONObject().put("type", "session").put("version", 3).put("id", id)
            .put("timestamp", timestamp).put("cwd", directory.absolutePath)
        val entry = JSONObject().put("type", "message").put("id", "entry-one").put("parentId", JSONObject.NULL)
            .put("timestamp", timestamp).put("message", JSONObject().put("role", "user")
                .put("content", "Saved project conversation").put("timestamp", System.currentTimeMillis()))
        file.writeText("$header\n$entry\n")
        try {
            suspend fun history(sessionId: String): List<String> {
                val session = ConversationSession(application, directory, sessionId)
                try {
                    val state = withTimeout(60_000) { session.state.first { it.phase != ChatPhase.Starting } }
                    assertEquals(state.error, ChatPhase.Ready, state.phase)
                    return state.messages.map { it.text }
                } finally {
                    session.close()
                }
            }
            assertEquals(listOf("Saved project conversation"), history(id))
            assertEquals(emptyList<String>(), history(UUID.randomUUID().toString()))
            assertEquals(listOf("Saved project conversation"), history(id))
        } finally {
            file.delete()
            directory.deleteRecursively()
        }
    }
}
