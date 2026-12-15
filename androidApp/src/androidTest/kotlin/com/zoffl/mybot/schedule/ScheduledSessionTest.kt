package com.zoffl.mybot.schedule

import com.zoffl.mybot.fixtures.mockDispatchers
import com.zoffl.mybot.fixtures.mockScheduledConversations
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.projects.StoredProjectsSnapshot
import com.zoffl.mybot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.mybot.gateway.schedule.ScheduledTask
import com.zoffl.mybot.gateway.schedule.ScheduledTaskStore
import com.zoffl.mybot.gateway.schedule.TaskAction
import com.zoffl.mybot.gateway.schedule.TaskSchedule
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.service.schedule.ScheduleService
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistryState
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.Dispatchers
import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Closeable
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
        private val store = ScheduledTaskStore(app, mockDispatchers(Dispatchers.IO))

        suspend fun save(task: ScheduledTask) = store.save(listOf(task)).assertSuccess()
        suspend fun saved(): ScheduledTask = store.load().assertSuccess().single()
        fun schedules() = ScheduleTasks(store, AndroidScheduleAlarms(app, mockDispatchers(Dispatchers.IO)), mockDispatchers())

        override fun close() { root.deleteRecursively() }
    }

    @Test
    fun attemptsSaveTheSameDispatchedConversationId() = runBlocking {
        Fixture().use { fixture ->
            fixture.save(fixture.task)
            var calls = 0
            val session = mockk<ProjectSession> {
                coEvery { runScheduledTurn("Check calendar") } coAnswers {
                    calls++
                    Result.Success("result-$calls")
                }
            }
            val projects = mockk<ProjectChats> {
                coEvery { sessionForScheduled(fixture.task.cwd) } returns Result.Success(session)
            }
            val schedules = fixture.schedules()
            fun runner(target: ScheduleTasks) = ScheduleService(
                target, mockk(), projects, mockk(), mockk(), mockk(), mockk(), mockDispatchers(Dispatchers.IO, Dispatchers.Main.immediate),
            )
            val first = requireNotNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!).assertSuccess())
            val firstRun = requireNotNull(first.lastRun)
            assertNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!).assertSuccess())
            val result = runner(schedules).execute(first).assertSuccess()
            schedules.finish(first, result.first, result.second).assertSuccess()
            val completed = fixture.saved()
            val completedRun = requireNotNull(completed.lastRun)
            assertEquals("result-1", completedRun.output)
            fixture.save(completed.copy(nextRunAt = Instant.now().minusSeconds(1).toString()))
            val reopened = fixture.schedules()
            val next = fixture.saved()
            val second = requireNotNull(reopened.claim(next.id, next.generation, next.nextRunAt!!).assertSuccess())
            assertNotEquals(firstRun.id, second.lastRun!!.id)
            val secondResult = runner(reopened).execute(second).assertSuccess()
            reopened.finish(second, secondResult.first, secondResult.second).assertSuccess()
            val last = fixture.saved()
            val lastRun = requireNotNull(last.lastRun)
            assertEquals("result-1", last.priorRuns.single().output)
            assertEquals("result-2", lastRun.output)
            assertEquals(2, calls)
            coVerify(exactly = 2) { projects.sessionForScheduled(fixture.task.cwd) }
        }
    }

    @Test
    fun persistedDirectoryAliasesDispatchToTheCanonicalFolder() = runBlocking {
        for (cwd in listOf("/projects/calendar/", "/projects//calendar", "/projects///calendar//")) {
            Fixture().use { fixture ->
                val task = fixture.task.copy(cwd = cwd)
                fixture.save(task)
                val location = SessionLocation("canonical-session", "/projects/calendar", ConversationOrigin.Bot)
                val session = mockk<ProjectSession> {
                    coEvery { runScheduledTurn("Check calendar") } returns Result.Success("done")
                }
                val conversations = mockScheduledConversations(location, session).apply {
                    every { state } returns MutableStateFlow(ProjectSessionRegistryState())
                    every { rejectedPrompts } returns emptyFlow()
                }
                val store = mockk<ProjectStore> {
                    coEvery { load() } returns Result.Success(StoredProjectsSnapshot())
                    coEvery { ensureOpenChatSessionId() } returns Result.Success("open-chat")
                    coEvery { ensureSessionIdForCwd("/projects/calendar") } returns Result.Success("canonical-session")
                }
                val projects = ProjectChats(store, ProjectLock(mockDispatchers()), conversations, mockDispatchers(Dispatchers.IO))
                val schedules = fixture.schedules()
                val runner = ScheduleService(schedules, mockk(), projects, mockk(), mockk(), mockk(), mockk(), mockDispatchers(Dispatchers.IO, Dispatchers.Main.immediate))
                val claimed = requireNotNull(schedules.claim(task.id, task.generation, task.nextRunAt!!).assertSuccess())
                assertEquals("completed" to "done", runner.execute(claimed).assertSuccess())
                coVerify(exactly = 1) { conversations.resolve(location) }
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
                assertTrue(schedules.tasks().assertSuccess().isEmpty())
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
                val session = mockk<ProjectSession>()
                val projects = mockk<ProjectChats> {
                    coEvery { sessionForScheduled(fixture.task.cwd) } coAnswers {
                        waiting.complete(Unit)
                        release.await()
                        Result.Success(session)
                    }
                }
                val schedules = fixture.schedules()
                val runner = ScheduleService(schedules, mockk(), projects, mockk(), mockk(), mockk(), mockk(), mockDispatchers(Dispatchers.IO, Dispatchers.Main.immediate))
                try {
                    val claimed = requireNotNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!).assertSuccess())
                    val execution = async { runner.execute(claimed).assertSuccess() }
                    waiting.await()
                    schedules.cancel(claimed.id).assertSuccess()
                    schedules.requireActive(claimed).assertFailure()
                    execution.cancel()
                    release.complete(Unit)
                    var cancelled = false
                    try { execution.await() } catch (_: CancellationException) { cancelled = true }
                    assertTrue(cancelled)
                    coVerify(exactly = 0) { session.runScheduledTurn(any()) }
                    val saved = fixture.saved()
                    val savedRun = requireNotNull(saved.lastRun)
                    assertEquals("cancelled", savedRun.status)
                } finally { release.complete(Unit) }
            }
        }
    }
}
