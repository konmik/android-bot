package com.zoffl.mybot.schedule

import com.zoffl.mybot.fixtures.mockScheduledConversations
import com.zoffl.mybot.fixtures.mockScheduledProjects
import com.zoffl.mybot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.mybot.service.schedule.ScheduledPromptRunner
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.stateful.projects.ProjectChats
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.Dispatchers

import com.zoffl.mybot.testDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.runtime.linuxProcesses
import java.io.Closeable
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.schedule.ScheduledTask
import com.zoffl.mybot.stateful.schedule.TaskAction
import com.zoffl.mybot.stateful.schedule.TaskSchedule

class ScheduledRunAcceptanceTest {
    private class Fixture : Closeable {
        private val context = InstrumentationRegistry.getInstrumentation().targetContext
        private val root = File(context.cacheDir, "scheduled-run-${UUID.randomUUID()}").apply { mkdirs() }
        val app = spyk(context.applicationContext as Application).apply {
            every { filesDir } answers { root }
        }
        private val due = Instant.now().minusSeconds(1).toString()
        val task = ScheduledTask(
            UUID.randomUUID().toString(), "Calendar", TaskSchedule.At(due), TaskAction.Pi("Check calendar"),
            "/projects/calendar", generation = UUID.randomUUID().toString(), requestId = "fixture", nextRunAt = due,
        )

        fun save() = File(root, "scheduled-tasks.json").writeText(Json.encodeToString(listOf(task)))
        fun corrupt() = File(root, "scheduled-tasks.json").writeText("invalid-json")
        fun contents() = File(root, "scheduled-tasks.json").readText()
        fun saved(): ScheduledTask = Json.decodeFromString<List<ScheduledTask>>(File(root, "scheduled-tasks.json").readText()).single()
        fun schedules(conversations: ProjectSessionRegistry = mockk()) =
            ScheduleTasks(app, linuxProcesses(app), AndroidScheduleAlarms(app), testDeviceControl(), Dispatchers.IO, conversations, ProjectLock())

        override fun close() { root.deleteRecursively() }
    }

    @Test
    fun corruptSavedTasksRemainFailuresWithoutOverwritingTheFile() = runBlocking {
        Fixture().use { fixture ->
            fixture.corrupt()
            val schedules = fixture.schedules()
            schedules.restore().assertFailure()
            schedules.command("list", buildJsonObject {
                put("operation", "list")
            }).assertFailure()
            assertEquals("invalid-json", fixture.contents())
        }
    }

    @Test
    fun completedRunKeepsItsSessionAndOutputAfterReload() = runBlocking {
        Fixture().use { fixture ->
            fixture.save()
            val sessionId = UUID.randomUUID().toString()
            val location = SessionLocation(sessionId, fixture.task.cwd, ConversationOrigin.Bot)
            var sends = 0
            val prompt = (fixture.task.action as TaskAction.Pi).prompt
            val session = mockk<ProjectSession>()
            val conversations = mockScheduledConversations(location, session)
            val schedules = fixture.schedules(conversations)
            val runner = spyk(ScheduledPromptRunner(schedules, mockScheduledProjects(location), conversations)) {
                coEvery { run(session, any(), prompt) } coAnswers {
                    val run = requireNotNull(fixture.saved().lastRun)
                    assertEquals(secondArg<String>(), run.id)
                    assertEquals(sessionId, run.sessionId)
                    sends++
                    Result.Success("Calendar checked")
                }
            }
            val job = Job()
            try {
                val claimed = requireNotNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!, job).assertSuccess())
                val result = runner.execute(claimed, claimed.action as TaskAction.Pi).assertSuccess()
                schedules.finish(claimed, result.first, result.second).assertSuccess()
                val reopened = fixture.schedules()
                val run = reopened.state.value.runs.getValue(fixture.task.cwd).single()
                assertEquals(1, sends)
                assertEquals("completed", fixture.saved().status)
                assertEquals("completed", run.status)
                assertEquals(sessionId, run.sessionId)
                assertNotEquals(run.id, run.sessionId)
                assertEquals("Calendar checked", fixture.saved().lastRun!!.output)
            } finally {
                job.cancel()
            }
        }
    }
}
