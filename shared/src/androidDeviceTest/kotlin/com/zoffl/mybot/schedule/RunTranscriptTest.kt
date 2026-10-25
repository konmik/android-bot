package com.zoffl.mybot.schedule

import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.chat.ChatContent
import com.zoffl.mybot.chat.ChatImages
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.ChatRow
import com.zoffl.mybot.chat.ScheduledRun
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RunTranscriptTest {
    private class Fixture : AutoCloseable {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "run-reader-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        }
        val run = ScheduledRun("run", "Calendar", "/projects/calendar", UUID.randomUUID().toString(), "2026-10-26T12:00:00Z", "completed", "2026-10-26 13:00:00")
        val session = File(context.filesDir, "linux/data/sessions/${run.sessionId}")
        private val bucket = MessageDigest.getInstance("SHA-256").digest(run.cwd.toByteArray()).joinToString("") { "%02x".format(it) }.take(24)
        val file = File(session, "experimental/durable-sessions/$bucket/1793016000000-${UUID.randomUUID()}/session.sqlite").apply { parentFile!!.mkdirs() }
        val reader = RunTranscript(context)
        init {
            SQLiteDatabase.openOrCreateDatabase(file, null).use {
                it.execSQL("CREATE TABLE durable_schema (singleton INTEGER PRIMARY KEY, version INTEGER NOT NULL)")
                it.execSQL("INSERT INTO durable_schema VALUES (1, 1)")
                it.execSQL("CREATE TABLE entries (id INTEGER PRIMARY KEY, conversation_id INTEGER NOT NULL, head INTEGER, commit_seq INTEGER NOT NULL, record TEXT NOT NULL)")
            }
        }
        fun entry(id: Int, model: String?, conversation: Int = 1, head: Int? = null) {
            val record = JSONObject()
            if (model != null) record.put("model", JSONArray(model))
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use {
                it.execSQL("INSERT INTO entries VALUES (?, ?, ?, ?, ?)", arrayOf<Any?>(id, conversation, head, id, record.toString()))
            }
        }
        override fun close() { root.deleteRecursively() }
    }

    @Test
    fun pagesKeepWholeEntriesAllRolesAndHistoryBeforeCompactionWithoutWriting() = runBlocking {
        Fixture().use { fixture ->
            fixture.entry(2, """[{"role":"user","content":"Check my calendar"}]""")
            val output = "Actual tool output ".repeat(150000)
            fixture.entry(3, JSONArray().put(JSONObject("""{"role":"assistant","content":[{"type":"text","text":"Checking"},{"type":"toolCall","id":"calendar-call","name":"shell","arguments":{"command":"calendar"}}]}"""))
                .put(JSONObject().put("role", "toolResult").put("toolCallId", "calendar-call").put("toolName", "shell").put("content", output)).toString())
            fixture.entry(4, null)
            fixture.entry(5, "[]")
            fixture.entry(6, """[{"role":"assistant","content":"Invitation found"}]""", head = 3)
            fixture.entry(7, """[{"role":"assistant","content":"Other conversation"}]""", conversation = 2)
            val beforeFiles = fixture.session.walkTopDown().filter { it.isFile }.associate { it.relativeTo(fixture.session).path to MessageDigest.getInstance("SHA-256").digest(it.readBytes()).toList() }
            val latest = fixture.reader.read(fixture.run, limit = 1)
            assertEquals(listOf("Invitation found"), latest.messages.map { it.text })
            assertEquals(6L, latest.before)
            val tools = fixture.reader.read(fixture.run, latest.before, limit = 1)
            assertEquals(listOf(ChatRole.Assistant, ChatRole.Tool), tools.messages.map { it.role })
            assertEquals(output, tools.messages.last().text)
            assertEquals(3L, tools.before)
            val first = fixture.reader.read(fixture.run, tools.before, limit = 1)
            assertEquals("Check my calendar", first.messages.single().text)
            assertNull(first.before)
            val messages = first.messages + tools.messages + latest.messages
            assertEquals(4, messages.map { it.id }.toSet().size)
            val tool = ChatState(messages = messages).rows.filterIsInstance<ChatRow.Tools>().single().tools.single()
            assertEquals("calendar-call", tool.id)
            assertEquals(output, tool.output)
            assertEquals(beforeFiles, fixture.session.walkTopDown().filter { it.isFile }.associate { it.relativeTo(fixture.session).path to MessageDigest.getInstance("SHA-256").digest(it.readBytes()).toList() })
        }
    }

    @Test
    fun readsCommittedEntriesWhileWriterIsOpenAndIgnoresUncommittedRows() = runBlocking {
        Fixture().use { fixture ->
            fixture.entry(2, """[{"role":"user","content":"Committed"}]""")
            SQLiteDatabase.openDatabase(fixture.file.path, null, SQLiteDatabase.OPEN_READWRITE).use { writer ->
                writer.enableWriteAheadLogging()
                writer.beginTransactionNonExclusive()
                try {
                    writer.execSQL("INSERT INTO entries VALUES (3, 1, NULL, 3, ?)", arrayOf("""{"model":[{"role":"assistant","content":"Uncommitted"}]}"""))
                    assertEquals(listOf("Committed"), fixture.reader.read(fixture.run).messages.map { it.text })
                    writer.setTransactionSuccessful()
                } finally { writer.endTransaction() }
                assertEquals(listOf("Committed", "Uncommitted"), fixture.reader.read(fixture.run).messages.map { it.text })
            }
        }
    }

    @Test
    fun inlineImagesRemainReadableWithoutCreatingSessionAttachments() = runBlocking {
        Fixture().use { fixture ->
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
            val bytes = ByteArrayOutputStream().use { output -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, output); output.toByteArray() }
            bitmap.recycle()
            val block = JSONObject().put("type", "image").put("mimeType", "image/png").put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
            fixture.entry(2, JSONArray().put(JSONObject().put("role", "toolResult").put("content", JSONArray().put(block))).toString())
            val message = fixture.reader.read(fixture.run).messages.single()
            val image = (message.content.single() as ChatContent.Image).image
            val images = ChatImages(fixture.context)
            assertArrayEquals(bytes, images.file(image).readBytes())
            assertEquals(2, images.preview(image).width)
            assertFalse(File(fixture.session, "attachments").exists())
        }
    }

    @Test
    fun unsupportedSchemaCorruptionAndWrongDirectoryAreErrors() = runBlocking {
        Fixture().use { fixture ->
            fixture.entry(2, """[{"role":"user","content":"Saved"}]""")
            assertNotNull(runCatching { fixture.reader.read(fixture.run.copy(cwd = "/projects/other")) }.exceptionOrNull())
            SQLiteDatabase.openDatabase(fixture.file.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.execSQL("UPDATE durable_schema SET version = 2") }
            assertTrue(runCatching { fixture.reader.read(fixture.run) }.exceptionOrNull()?.message.orEmpty().contains("version"))
            SQLiteDatabase.openDatabase(fixture.file.path, null, SQLiteDatabase.OPEN_READWRITE).use {
                it.execSQL("UPDATE durable_schema SET version = 1")
                it.execSQL("UPDATE entries SET record = 'broken'")
            }
            assertNotNull(runCatching { fixture.reader.read(fixture.run) }.exceptionOrNull())
            val corrupt = ByteArray(4096) { 42 }
            fixture.file.writeBytes(corrupt)
            assertNotNull(runCatching { fixture.reader.read(fixture.run) }.exceptionOrNull())
            assertArrayEquals(corrupt, fixture.file.readBytes())
        }
    }
}
