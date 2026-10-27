package com.zoffl.mybot.schedule

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.runtime.agentEnvironment
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduledRunAcceptanceTest {
    private class Fixture : AutoCloseable {
        private val context = InstrumentationRegistry.getInstrumentation().targetContext
        private val root = File(context.cacheDir, "scheduled-run-${UUID.randomUUID()}").apply { mkdirs() }
        val app = object : Application() {
            init { attachBaseContext(context) }
            override fun getFilesDir() = root
        }
        private val due = Instant.now().minusSeconds(1).toString()
        val task = ScheduledTask(
            UUID.randomUUID().toString(), "Calendar", TaskSchedule.At(due), TaskAction.Pi("Check calendar"),
            "/projects/calendar", generation = UUID.randomUUID().toString(), requestId = "fixture", nextRunAt = due,
        )

        fun save() = File(root, "scheduled-tasks.json").writeText(Json.encodeToString(listOf(task)))
        fun saved(): ScheduledTask = Json.decodeFromString<List<ScheduledTask>>(File(root, "scheduled-tasks.json").readText()).single()
        fun schedules(runner: ScheduledPromptRunner) = ScheduleTasks(app, agentEnvironment(app), runner)

        fun record(sessionId: String, cwd: String, prompt: String) {
            val bucket = MessageDigest.getInstance("SHA-256").digest(cwd.toByteArray()).joinToString("") { "%02x".format(it) }.take(24)
            val file = File(root, "linux/data/sessions/$sessionId/experimental/durable-sessions/$bucket/${System.currentTimeMillis()}-${UUID.randomUUID()}/session.sqlite")
            check(file.parentFile!!.mkdirs())
            val records = listOf(
                JSONArray().put(JSONObject().put("role", "user").put("content", prompt)),
                JSONArray().put(JSONObject().put("role", "assistant").put("content", JSONArray()
                    .put(JSONObject().put("type", "toolCall").put("id", "phone-call").put("name", "phone")
                        .put("arguments", JSONObject().put("operation", "screenshot")))))
                    .put(JSONObject().put("role", "toolResult").put("toolCallId", "phone-call").put("toolName", "phone")
                        .put("content", "Fixture screenshot captured")),
                JSONArray().put(JSONObject().put("role", "assistant").put("content", "Calendar checked")),
            )
            SQLiteDatabase.openOrCreateDatabase(file, null).use { database ->
                database.execSQL("CREATE TABLE durable_schema (singleton INTEGER PRIMARY KEY, version INTEGER NOT NULL)")
                database.execSQL("INSERT INTO durable_schema VALUES (1, 1)")
                database.execSQL("CREATE TABLE entries (id INTEGER PRIMARY KEY, conversation_id INTEGER NOT NULL, head INTEGER, commit_seq INTEGER NOT NULL, record TEXT NOT NULL)")
                records.forEachIndexed { index, model ->
                    val id = index + 1
                    database.execSQL("INSERT INTO entries VALUES (?, 1, NULL, ?, ?)",
                        arrayOf<Any>(id, id, JSONObject().put("model", model).toString()))
                }
            }
        }

        override fun close() { root.deleteRecursively() }
    }

    @Test
    fun completedRunKeepsItsSessionAndTranscriptAfterReload() = runBlocking {
        Fixture().use { fixture ->
            fixture.save()
            val sessionId = UUID.randomUUID().toString()
            var sends = 0
            val schedules = fixture.schedules { cwd, prompt, dispatch ->
                assertEquals(fixture.task.cwd, cwd)
                assertEquals((fixture.task.action as TaskAction.Pi).prompt, prompt)
                assertTrue(dispatch(sessionId) {
                    assertEquals(sessionId, fixture.saved().lastRun!!.sessionId)
                    fixture.record(sessionId, cwd, prompt)
                    sends++
                    true
                })
                "Calendar checked"
            }
            val job = Job()
            try {
                val claimed = requireNotNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!, job))
                val result = schedules.execute(claimed)
                schedules.finish(claimed, result.first, result.second)
                val reopened = fixture.schedules { _, _, _ -> error("Reading saved runs must not execute a prompt.") }
                val run = reopened.runs.value.getValue(fixture.task.cwd).single()
                assertEquals(1, sends)
                assertEquals("completed", fixture.saved().status)
                assertEquals("completed", run.status)
                assertEquals(sessionId, run.sessionId)
                assertNotEquals(run.id, run.sessionId)
                assertEquals("Calendar checked", fixture.saved().lastRun!!.output)
                val messages = RunTranscript(fixture.app).read(run).messages
                assertEquals(listOf(ChatRole.User, ChatRole.Assistant, ChatRole.Tool, ChatRole.Assistant), messages.map { it.role })
                assertEquals("Check calendar", messages.first().text)
                assertEquals("phone", messages[2].toolName)
                assertEquals("phone-call", messages[2].toolCallId)
                assertEquals("Fixture screenshot captured", messages[2].text)
                assertEquals("Calendar checked", messages.last().text)
            } finally {
                job.cancel()
            }
        }
    }
}
