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
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.Dispatchers

import com.zoffl.mybot.testDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Closeable
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.runtime.linuxProcesses
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.schedule.TaskReference
import com.zoffl.mybot.stateful.schedule.ScheduledTask
import com.zoffl.mybot.stateful.schedule.TaskAction
import com.zoffl.mybot.stateful.schedule.TaskSchedule

class ScheduledSessionTest {
    private class Fixture : Closeable {
        private val context = InstrumentationRegistry.getInstrumentation().targetContext
        private val root = File(context.cacheDir, "scheduled-session-${UUID.randomUUID()}").apply { mkdirs() }
        val app = spyk(context.applicationContext as Application).apply {
            every { filesDir } answers { root }
        }
        val task = ScheduledTask(
            UUID.randomUUID().toString(), "Calendar", TaskSchedule.At(Instant.now().minusSeconds(1).toString()),
            TaskAction.Pi("Check calendar"), "/projects/calendar", generation = UUID.randomUUID().toString(),
            requestId = "fixture", nextRunAt = Instant.now().minusSeconds(1).toString(),
        )

        fun save(task: ScheduledTask) = File(root, "scheduled-tasks.json").writeText(Json.encodeToString(listOf(task)))
        fun saved(): ScheduledTask = Json.decodeFromString<List<ScheduledTask>>(File(root, "scheduled-tasks.json").readText()).single()
        fun schedules(conversations: ProjectSessionRegistry = mockk()) =
            ScheduleTasks(app, linuxProcesses(app), AndroidScheduleAlarms(app), testDeviceControl(), Dispatchers.IO, conversations, ProjectLock())

        override fun close() { root.deleteRecursively() }
    }

    @Test
    fun attemptsSaveTheSameDispatchedConversationId() = runBlocking {
        Fixture().use { fixture ->
            fixture.save(fixture.task)
            val firstSessionId = UUID.randomUUID().toString()
            val location = SessionLocation(firstSessionId, fixture.task.cwd, ConversationOrigin.Bot)
            val calls = mutableListOf<String>()
            val session = mockk<ProjectSession>()
            val projects = mockScheduledProjects(location)
            val conversations = mockScheduledConversations(location, session)
            val schedules = fixture.schedules(conversations)
            fun runner(target: ScheduleTasks) = spyk(ScheduledPromptRunner(target, projects, conversations)) {
                coEvery { run(session, any(), "Check calendar") } coAnswers {
                    calls += secondArg<String>()
                    Result.Success("result-${calls.size}")
                }
            }
            val job = Job()
            try {
                val first = requireNotNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!, job).assertSuccess())
                val firstRun = requireNotNull(first.lastRun)
                assertNull(firstRun.sessionId)
                assertNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!, Job()).assertSuccess())
                val result = runner(schedules).execute(first, first.action as TaskAction.Pi).assertSuccess()
                schedules.finish(first, result.first, result.second).assertSuccess()
                val completed = fixture.saved()
                val completedRun = requireNotNull(completed.lastRun)
                assertEquals(firstSessionId, completedRun.sessionId)
                assertNotEquals(completedRun.id, completedRun.sessionId)
                assertEquals("result-1", completedRun.output)
                fixture.save(completed.copy(nextRunAt = Instant.now().minusSeconds(1).toString()))
                val reopened = fixture.schedules(conversations)
                val next = fixture.saved()
                val second = requireNotNull(reopened.claim(next.id, next.generation, next.nextRunAt!!, job).assertSuccess())
                assertNotEquals(firstRun.id, second.lastRun!!.id)
                val secondResult = runner(reopened).execute(second, second.action as TaskAction.Pi).assertSuccess()
                reopened.finish(second, secondResult.first, secondResult.second).assertSuccess()
                val last = fixture.saved()
                val lastRun = requireNotNull(last.lastRun)
                assertEquals(firstSessionId, lastRun.sessionId)
                assertEquals(firstSessionId, last.priorRuns.single().sessionId)
                assertEquals("result-1", last.priorRuns.single().output)
                assertEquals("result-2", lastRun.output)
                assertEquals(listOf(firstRun.id, lastRun.id), calls)
            } finally { job.cancel() }
        }
    }

    @Test
    fun persistedDirectoryAliasesDispatchToTheCanonicalFolder() = runBlocking {
        for (cwd in listOf("/projects/calendar/", "/projects//calendar", "/projects///calendar//")) {
            Fixture().use { fixture ->
                val task = fixture.task.copy(cwd = cwd)
                fixture.save(task)
                val location = SessionLocation("canonical-session", "/projects/calendar", ConversationOrigin.Bot)
                val session = mockk<ProjectSession>()
                val conversations = mockScheduledConversations(location, session)
                val schedules = fixture.schedules(conversations)
                val runner = spyk(ScheduledPromptRunner(schedules, mockScheduledProjects(location), conversations)) {
                    coEvery { run(session, any(), "Check calendar") } returns Result.Success("done")
                }
                val job = Job()
                try {
                    val claimed = requireNotNull(schedules.claim(task.id, task.generation, task.nextRunAt!!, job).assertSuccess())
                    assertEquals("completed" to "done", runner.execute(claimed, claimed.action as TaskAction.Pi).assertSuccess())
                    assertEquals("canonical-session", fixture.saved().lastRun!!.sessionId)
                } finally { job.cancel() }
            }
        }
    }

    @Test
    fun deletingAFolderRemovesPersistedAliasesAndTheirChildren() = runBlocking {
        for (cwd in listOf("/projects/calendar/", "/projects//calendar", "/projects//calendar//child/")) {
            Fixture().use { fixture ->
                fixture.save(fixture.task.copy(cwd = cwd))
                val schedules = fixture.schedules()
                schedules.deleteForDirectory("/projects/calendar/").assertSuccess()
                val listed = schedules.command("list", buildJsonObject { put("operation", "list") }).assertSuccess()
                assertTrue(listed.getValue("tasks").jsonArray.isEmpty())
            }
        }
    }

    @Test
    fun cancellationWhileWaitingPreventsDispatchAndSessionAssignment() = runBlocking {
        supervisorScope {
            Fixture().use { fixture ->
                fixture.save(fixture.task)
                val waiting = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val location = SessionLocation("canonical-session", fixture.task.cwd, ConversationOrigin.Bot)
                val projects = mockk<ProjectChats> {
                    coEvery { forDirectory(location.cwd) } coAnswers {
                        waiting.complete(Unit)
                        release.await()
                        Result.Success(location)
                    }
                }
                val session = mockk<ProjectSession>()
                val conversations = mockScheduledConversations(location, session)
                val schedules = fixture.schedules(conversations)
                val runner = spyk(ScheduledPromptRunner(schedules, projects, conversations))
                val job = Job()
                try {
                    val claimed = requireNotNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!, job).assertSuccess())
                    val execution = async { runner.execute(claimed, claimed.action as TaskAction.Pi).assertSuccess() }
                    waiting.await()
                    schedules.command("cancel", buildJsonObject { put("operation", "cancel"); put("id", TaskReference.encode(claimed.id)) }).assertSuccess()
                    release.complete(Unit)
                    var cancelled = false
                    try { execution.await() } catch (_: CancellationException) { cancelled = true }
                    assertTrue(cancelled)
                    assertTrue(job.isCancelled)
                    coVerify(exactly = 0) { runner.run(any(), any(), any()) }
                    val saved = fixture.saved()
                    val savedRun = requireNotNull(saved.lastRun)
                    assertEquals("cancelled", savedRun.status)
                    assertNull(savedRun.sessionId)
                } finally { release.complete(Unit); job.cancel() }
            }
        }
    }
}
