package com.zoffl.mybot.schedule

import kotlinx.coroutines.Dispatchers

import com.zoffl.mybot.testDeviceControl
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.runtime.agentProcessLauncher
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
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.schedule.ScheduledPromptRunner
import com.zoffl.mybot.stateful.schedule.ScheduledTask
import com.zoffl.mybot.stateful.schedule.TaskAction
import com.zoffl.mybot.stateful.schedule.TaskSchedule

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
        fun corrupt() = File(root, "scheduled-tasks.json").writeText("invalid-json")
        fun contents() = File(root, "scheduled-tasks.json").readText()
        fun saved(): ScheduledTask = Json.decodeFromString<List<ScheduledTask>>(File(root, "scheduled-tasks.json").readText()).single()
        fun schedules(runner: ScheduledPromptRunner) = ScheduleTasks(app, agentProcessLauncher(app), deviceControl = testDeviceControl(), runPi = runner, ioDispatcher = Dispatchers.IO)

        override fun close() { root.deleteRecursively() }
    }

    @Test
    fun corruptSavedTasksRemainFailuresWithoutOverwritingTheFile() = runBlocking {
        Fixture().use { fixture ->
            fixture.corrupt()
            val schedules = fixture.schedules { _, _, _ -> error("Invalid saved tasks must not dispatch.") }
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
            var sends = 0
            val schedules = fixture.schedules { cwd, prompt, dispatch ->
                assertEquals(fixture.task.cwd, cwd)
                assertEquals((fixture.task.action as TaskAction.Pi).prompt, prompt)
                assertTrue(dispatch(sessionId) {
                    assertEquals(sessionId, fixture.saved().lastRun!!.sessionId)
                    sends++
                    true
                }.assertSuccess())
                Result.Success("Calendar checked")
            }
            val job = Job()
            try {
                val claimed = requireNotNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!, job).assertSuccess())
                val result = schedules.execute(claimed).assertSuccess()
                schedules.finish(claimed, result.first, result.second).assertSuccess()
                val reopened = fixture.schedules { _, _, _ -> error("Reading saved runs must not execute a prompt.") }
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
