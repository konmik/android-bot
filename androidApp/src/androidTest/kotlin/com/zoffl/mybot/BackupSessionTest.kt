package com.zoffl.mybot

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.backup.BackupBusyException
import com.zoffl.mybot.backup.SessionBackup
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.projects.ProjectSessions
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.settings.BackupSettings
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class BackupSessionTest {
    @Test
    fun backsUpActualConversationToConfiguredServer() = runBlocking<Unit> {
        val arguments = InstrumentationRegistry.getArguments()
        val host = arguments.getString("ftpHost").orEmpty()
        assumeTrue("Real conversation backup verification needs connection arguments.", host.isNotBlank())
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val preferences = application.getSharedPreferences("projects", Context.MODE_PRIVATE)
        val originalItems = preferences.getString("items", null)
        val originalSelected = preferences.getString("selected", null)
        val settingsFile = File(application.noBackupFilesDir, "backup-connection.json")
        val originalSettings = settingsFile.takeIf { it.exists() }?.readBytes()
        val settings = BackupSettings(application.noBackupFilesDir)
        val connection = BackupConnection(
            host = host,
            port = arguments.getString("ftpPort") ?: "22",
            username = arguments.getString("ftpUser").orEmpty(),
            password = arguments.getString("ftpPassword").orEmpty(),
            folder = arguments.getString("ftpFolder") ?: "/",
        )
        val folder = "backup-history-${UUID.randomUUID()}"
        val projectDirectory = File(application.filesDir, "projects/$folder")
        val sessionDirectory = File(application.filesDir, "pi/sessions")
        val sessions = ProjectSessions(application)
        var sessionId: String? = null
        try {
            sessions.select(null)
            val initial = withTimeout(60_000) { sessions.state.first { it.phase != ChatPhase.Starting } }
            assertEquals(initial.error, ChatPhase.Ready, initial.phase)
            sessions.create("Backup history verification", folder)
            sessionId = checkNotNull(sessions.projects.value.selected?.sessionId)
            val opened = withTimeout(60_000) { sessions.state.first { it.phase != ChatPhase.Starting } }
            assertEquals(opened.error, ChatPhase.Ready, opened.phase)
            val prompt = "Reply with only the words Backup history verified. Do not use tools."
            sessions.send(prompt)
            val completed = withTimeout(90_000) {
                sessions.state.first {
                    it.phase == ChatPhase.Failed || (it.phase == ChatPhase.Ready &&
                        (it.error != null || it.messages.any { message -> message.role == ChatRole.Assistant }))
                }
            }
            assertEquals(completed.error, ChatPhase.Ready, completed.phase)
            assertNull(completed.error)
            val assistantText = completed.messages.filter { it.role == ChatRole.Assistant }.joinToString("\n") { it.text }
            assertTrue("The assistant must return a real assistant response.", assistantText.isNotBlank())
            assertTrue(completed.messages.any { it.role == ChatRole.User && it.text == prompt })
            val sessionFile = sessionDirectory.walkTopDown().filter { it.isFile && it.extension == "jsonl" }.firstOrNull {
                it.bufferedReader().use { reader ->
                    reader.readLine()?.let { header -> JSONObject(header).optString("id") == sessionId } == true
                }
            }
            assertTrue("The assistant must persist the selected project's session.", sessionFile != null)
            val entries = checkNotNull(sessionFile).readLines().filter { it.isNotBlank() }.map { JSONObject(it) }
            assertEquals(sessionId, entries.first().getString("id"))
            val messages = entries.filter { it.optString("type") == "message" }.map { it.getJSONObject("message") }
            assertTrue("The persisted session must contain the actual user prompt.", messages.any {
                it.optString("role") == "user" && it.get("content").toString().contains(prompt)
            })
            assertTrue("The persisted session must contain the actual assistant response.", messages.any {
                it.optString("role") == "assistant" && it.get("content").toString().contains(assistantText)
            })
            settings.save(connection)
            val filename = sessions.backup { projects ->
                SessionBackup(application).upload(settings.load(), projects, sessions.chatSessionId)
            }
            assertTrue(filename.startsWith("backup-") && filename.endsWith(".zip"))
            Log.i("RealSessionBackupTest", "Uploaded $filename with session $sessionId")
        } finally {
            sessions.close()
            check(preferences.edit().putString("items", originalItems).putString("selected", originalSelected).commit())
            if (originalSettings == null) settingsFile.delete() else settingsFile.writeBytes(originalSettings)
            projectDirectory.deleteRecursively()
            sessionDirectory.walkTopDown().filter { it.isFile && it.extension == "jsonl" }.forEach { file ->
                val id = file.bufferedReader().use { reader ->
                    reader.readLine()?.let { runCatching { JSONObject(it).optString("id") }.getOrNull() }
                }
                if (id != null && id == sessionId) file.delete()
            }
        }
    }

    @Test
    fun backupRejectsOtherBackupsAndPreventsPromptsUntilItFinishes() = runBlocking {
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val sessions = ProjectSessions(application)
        try {
            sessions.select(null)
            val state = withTimeout(90_000) {
                sessions.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed }
            }
            assertEquals(state.error, ChatPhase.Ready, state.phase)
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val backup = async {
                sessions.backup {
                    entered.complete(Unit)
                    finish.await()
                    "verified.zip"
                }
            }
            try {
                withTimeout(10_000) { entered.await() }
                sessions.send("This prompt must not run during backup")
                assertEquals(ChatPhase.Ready, sessions.state.value.phase)
                val rejected = runCatching { sessions.backup { error("A second backup must not run") } }.exceptionOrNull()
                assertTrue(rejected is BackupBusyException)
            } finally {
                finish.complete(Unit)
            }
            assertEquals("verified.zip", backup.await())
            assertEquals("next.zip", sessions.backup { "next.zip" })
            assertTrue(runCatching { sessions.backup { error("Upload failed") } }.isFailure)
            assertEquals("retry.zip", sessions.backup { "retry.zip" })
        } finally {
            sessions.close()
        }
    }
}
