package com.zoffl.mybot.schedule

import com.zoffl.mybot.stateful.schedule.PromptDispatch
import com.zoffl.mybot.stateful.projects.ProjectChats
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.Dispatchers

import com.zoffl.mybot.testDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.runtime.agentProcessLauncher
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.schedule.TaskReference
import com.zoffl.mybot.stateful.schedule.ScheduledTask
import com.zoffl.mybot.stateful.schedule.TaskAction
import com.zoffl.mybot.stateful.schedule.TaskSchedule

class ScheduledSessionTest {
    private class Fixture : AutoCloseable {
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
        override fun close() { root.deleteRecursively() }
    }

    @Test
    fun attemptsSaveTheirDistinctDispatchedConversationIds() = runBlocking {
        Fixture().use { fixture ->
            fixture.save(fixture.task)
            val firstSessionId = UUID.randomUUID().toString()
            val secondSessionId = UUID.randomUUID().toString()
            val calls = mutableListOf<Pair<String, String>>()
            var sends = 0
            val schedules = ScheduleTasks(fixture.app, agentProcessLauncher(fixture.app), deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO, runPi = mockk<ProjectChats> {
                coEvery { this@mockk.runScheduledPrompt(any(), any(), any()) } coAnswers {
                    val cwd = firstArg<String>()
                    val prompt = secondArg<String>()
                    val dispatch = thirdArg<PromptDispatch>()
                calls += cwd to prompt
                assertTrue(dispatch(firstSessionId, mockk<() -> Boolean> { every { this@mockk.invoke() } answers { sends++; true } }).assertSuccess())
                Result.Success("result-$sends")

                }
            })
            val job = Job()
            try {
                val first = requireNotNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!, job).assertSuccess())
                val firstRun = requireNotNull(first.lastRun)
                assertNull(firstRun.sessionId)
                assertNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!, Job()).assertSuccess())
                val result = schedules.execute(first).assertSuccess()
                schedules.finish(first, result.first, result.second).assertSuccess()
                val completed = fixture.saved()
                val completedRun = requireNotNull(completed.lastRun)
                assertEquals(firstSessionId, completedRun.sessionId)
                assertNotEquals(completedRun.id, completedRun.sessionId)
                assertEquals("result-1", completedRun.output)
                fixture.save(completed.copy(nextRunAt = Instant.now().minusSeconds(1).toString()))
                val reopened = ScheduleTasks(fixture.app, agentProcessLauncher(fixture.app), deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO, runPi = mockk<ProjectChats> {
                coEvery { this@mockk.runScheduledPrompt(any(), any(), any()) } coAnswers {
                    val cwd = firstArg<String>()
                    val prompt = secondArg<String>()
                    val dispatch = thirdArg<PromptDispatch>()
                    calls += cwd to prompt
                    assertTrue(dispatch(secondSessionId, mockk<() -> Boolean> { every { this@mockk.invoke() } answers { sends++; true } }).assertSuccess())
                    Result.Success("result-$sends")

                }
            })
                val next = fixture.saved()
                val second = requireNotNull(reopened.claim(next.id, next.generation, next.nextRunAt!!, job).assertSuccess())
                assertNotEquals(firstRun.id, second.lastRun!!.id)
                val secondResult = reopened.execute(second).assertSuccess()
                reopened.finish(second, secondResult.first, secondResult.second).assertSuccess()
                val last = fixture.saved()
                val lastRun = requireNotNull(last.lastRun)
                assertEquals(secondSessionId, lastRun.sessionId)
                assertEquals(firstSessionId, last.priorRuns.single().sessionId)
                assertNotEquals(lastRun.sessionId, last.priorRuns.single().sessionId)
                assertEquals("result-1", last.priorRuns.single().output)
                assertEquals("result-2", lastRun.output)
                assertEquals(List(2) { "/projects/calendar" to "Check calendar" }, calls)
            } finally { job.cancel() }
        }
    }

    @Test
    fun persistedDirectoryAliasesDispatchToTheCanonicalFolder() = runBlocking {
        for (cwd in listOf("/projects/calendar/", "/projects//calendar", "/projects///calendar//")) {
            Fixture().use { fixture ->
                val task = fixture.task.copy(cwd = cwd)
                fixture.save(task)
                val schedules = ScheduleTasks(fixture.app, agentProcessLauncher(fixture.app), deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO, runPi = mockk<ProjectChats> {
                coEvery { this@mockk.runScheduledPrompt(any(), any(), any()) } coAnswers {
                    val actualCwd = firstArg<String>()
                    val dispatch = thirdArg<PromptDispatch>()
                    assertEquals("/projects/calendar", actualCwd)
                    assertTrue(dispatch("canonical-session", mockk<() -> Boolean> { every { this@mockk.invoke() } answers { true } }).assertSuccess())
                    Result.Success("done")

                }
            })
                val job = Job()
                try {
                    val claimed = requireNotNull(schedules.claim(task.id, task.generation, task.nextRunAt!!, job).assertSuccess())
                    assertEquals("completed" to "done", schedules.execute(claimed).assertSuccess())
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
                val schedules = ScheduleTasks(fixture.app, agentProcessLauncher(fixture.app), deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO, runPi = mockk<ProjectChats> {
                coEvery { this@mockk.runScheduledPrompt(any(), any(), any()) } coAnswers {
 error("A deleted task must not dispatch.")
                }
            })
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
                var sent = false
                val schedules = ScheduleTasks(fixture.app, agentProcessLauncher(fixture.app), deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO, runPi = mockk<ProjectChats> {
                coEvery { this@mockk.runScheduledPrompt(any(), any(), any()) } coAnswers {
                    val dispatch = thirdArg<PromptDispatch>()
                    waiting.complete(Unit)
                    release.await()
                    dispatch("canonical-session", mockk<() -> Boolean> { every { this@mockk.invoke() } answers { sent = true; true } }).assertSuccess()
                    Result.Success("unexpected")

                }
            })
                val job = Job()
                try {
                    val claimed = requireNotNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!, job).assertSuccess())
                    val execution = async { schedules.execute(claimed).assertSuccess() }
                    waiting.await()
                    schedules.command("cancel", buildJsonObject { put("operation", "cancel"); put("id", TaskReference.encode(claimed.id)) }).assertSuccess()
                    release.complete(Unit)
                    var cancelled = false
                    try { execution.await() } catch (_: CancellationException) { cancelled = true }
                    assertTrue(cancelled)
                    assertTrue(job.isCancelled)
                    assertFalse(sent)
                    val saved = fixture.saved()
                    val savedRun = requireNotNull(saved.lastRun)
                    assertEquals("cancelled", savedRun.status)
                    assertNull(savedRun.sessionId)
                } finally { release.complete(Unit); job.cancel() }
            }
        }
    }
}
