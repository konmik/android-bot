package com.zoffl.android.bot.schedule

import com.zoffl.android.bot.fixtures.mockCrashReporter
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.fixtures.mockScheduledConversations
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.projects.StoredProjectsSnapshot
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.gateway.runtime.HostCommand
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.gateway.runtime.hostEventEnvelope
import com.zoffl.android.bot.gateway.runtime.toJsonObject
import com.zoffl.android.bot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.ScheduledTaskStore
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.zoffl.android.bot.gateway.device.DeviceResult
import com.zoffl.android.bot.stateful.device.DeviceCommandRouter
import com.zoffl.android.bot.stateful.device.DeviceSocketServer
import com.zoffl.android.bot.ScheduleService
import com.zoffl.android.bot.stateful.chat.ConversationOrigin
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.AppVisibility
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.device.VirtualScreenSettings
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.projects.ProjectSession
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistryState
import com.zoffl.android.bot.stateful.projects.SessionLocation
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.map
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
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

        private fun defaultSetup() = mockk<AndroidAdbSetup> { coEvery { start() } returns false }
        private fun defaultVirtualScreen() = mockk<VirtualScreenSettings> { coEvery { ensureLoaded() } returns Result.Success(Unit) }
        private fun defaultSocketServer() = mockk<DeviceSocketServer> { coEvery { start() } returns Result.Success(Unit) }

        fun service(
            schedules: ScheduleTasks,
            projects: ProjectChats,
            device: AndroidDeviceControl = mockk(),
            lock: ProjectLock = mockk(),
            dispatchers: AppDispatchers = mockDispatchers(Dispatchers.IO, Dispatchers.Main.immediate),
            setup: AndroidAdbSetup = defaultSetup(),
            virtualScreenSettings: VirtualScreenSettings = defaultVirtualScreen(),
            socketServer: DeviceSocketServer = defaultSocketServer(),
        ) = ScheduleService(schedules, setup, virtualScreenSettings, socketServer, projects, mockk(), device, lock, mockk(), dispatchers, mockk(relaxed = true), mockCrashReporter())

        override fun close() { root.deleteRecursively() }
    }

    @Test
    fun attemptsSaveTheSameDispatchedConversationId() = runBlocking {
        Fixture().use { fixture ->
            fixture.save(fixture.task)
            var calls = 0
            val projects = mockk<ProjectChats> {
                coEvery { runScheduledTurn(fixture.task.cwd, "Check calendar") } coAnswers {
                    calls++
                    Result.Success("result-$calls")
                }
            }
            val schedules = fixture.schedules()
            fun runner(target: ScheduleTasks) = fixture.service(target, projects)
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
            coVerify(exactly = 2) { projects.runScheduledTurn(fixture.task.cwd, "Check calendar") }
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
                    coEvery { ensureSessionIdForCwd("/workspace") } returns Result.Success("open-chat")
                    coEvery { ensureSessionIdForCwd("/projects/calendar") } returns Result.Success("canonical-session")
                }
                val schedules = fixture.schedules()
                val projects = ProjectChats(store, ProjectLock(mockDispatchers()), conversations, schedules, mockDispatchers(Dispatchers.IO))
                val runner = fixture.service(schedules, projects)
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
                val projects = mockk<ProjectChats> {
                    coEvery { runScheduledTurn(fixture.task.cwd, "Check calendar") } coAnswers {
                        waiting.complete(Unit)
                        release.await()
                        Result.Success(null)
                    }
                }
                val schedules = fixture.schedules()
                val runner = fixture.service(schedules, projects)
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
                    val saved = fixture.saved()
                    val savedRun = requireNotNull(saved.lastRun)
                    assertEquals("cancelled", savedRun.status)
                } finally { release.complete(Unit) }
            }
        }
    }

    @Test
    fun scheduledPiTaskRunsAfterSessionUnloadSuspendsTheRegistry() = runBlocking {
        Fixture().use { fixture ->
            fixture.save(fixture.task)
            val workers = mutableMapOf<HostSessionKey, Channel<Result<JsonObject, String>>>()
            fun snapshot(
                messages: List<JsonObject> = emptyList(),
                isBusy: Boolean = false,
                activity: String = "idle",
            ) = buildJsonObject {
                put("type", "snapshot")
                putJsonObject("data") {
                    put("messages", JsonArray(messages))
                    put("historyCursor", JsonNull)
                    put("hasOlderMessages", false)
                    put("isStreaming", false)
                    put("isBusy", isBusy)
                    put("thinkingLevel", "off")
                    put("activity", activity)
                    put("activityMessage", "")
                }
            }
            fun textMessage(role: String, text: String, id: String? = null) = buildJsonObject {
                put("role", role)
                if (id != null) put("id", id)
                putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", text) }) }
            }
            val host = mockk<AgentHostGateway> {
                coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                    val key = HostSessionKey(workers.size.toLong() + 1L)
                    val events = Channel<Result<JsonObject, String>>(Channel.UNLIMITED)
                    workers[key] = events
                    check(events.trySend(Result.Success(snapshot())).isSuccess)
                    Result.Success(key)
                }
                every { events(any()) } answers { workers.getValue(firstArg()).receiveAsFlow().map { it.map(::hostEventEnvelope) } }
                every { send(any(), any()) } answers {
                    val key = firstArg<HostSessionKey>()
                    val command = secondArg<HostCommand<*>>().toJsonObject()
                    val type = command.getValue("type").jsonPrimitive.content
                    val events = workers.getValue(key)
                    val reply = buildJsonObject {
                        put("id", command.getValue("id").jsonPrimitive.content)
                        put("type", "response")
                        put("command", type)
                        put("success", true)
                    }
                    when (type) {
                        "clear" -> {
                            check(events.trySend(Result.Success(snapshot())).isSuccess)
                            check(events.trySend(Result.Success(reply)).isSuccess)
                        }
                        "prompt" -> {
                            val prompt = command.getValue("message").jsonPrimitive.content
                            val id = command.getValue("id").jsonPrimitive.content
                            check(events.trySend(Result.Success(reply)).isSuccess)
                            check(events.trySend(Result.Success(snapshot(isBusy = true, activity = "working"))).isSuccess)
                            check(events.trySend(Result.Success(snapshot(listOf(
                                textMessage("user", prompt, "user-$id"),
                                textMessage("assistant", "Calendar checked", "assistant-$id"),
                            )))).isSuccess)
                        }
                    }
                    Result.Success(Unit)
                }
                every { closeSession(any()) } answers { workers.getValue(firstArg()).close().let {} }
                coEvery { awaitClosed(any()) } returns Result.Success(Unit)
            }
            val device = mockk<AndroidDeviceControl> {
                every { state } returns MutableStateFlow<DeviceState>(Readiness.NotSetUp)
                every { register(any(), any()) } returns "owner"
                every { resume(any(), any()) } returns Unit
                coEvery { finish(any()) } returns Unit
                coEvery { unregister(any()) } returns Unit
            }
            val dispatchers = mockDispatchers(Dispatchers.IO, Dispatchers.Main.immediate)
            val storage = AgentStorage(fixture.app, dispatchers)
            val store = ProjectStore(fixture.app, storage, dispatchers)
            val lock = ProjectLock(dispatchers)
            val registry = ProjectSessionRegistry(host, device, store, dispatchers, lock, AppVisibility(dispatchers))
            val schedules = fixture.schedules()
            val projects = ProjectChats(store, lock, registry, schedules, dispatchers)
            try {
                projects.restoreSelected().assertSuccess()
                projects.unload().assertSuccess()
                val runner = fixture.service(schedules, projects, device, lock, dispatchers)
                val claimed = requireNotNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!).assertSuccess())
                assertEquals("completed" to "Calendar checked", runner.execute(claimed).assertSuccess())
            } finally {
                projects.unload()
            }
        }
    }

    @Test
    fun scheduledPiTaskReplacesStaleSocketAndAcceptsBridgeConnectionsWithoutSessionService() = runBlocking {
        Fixture().use { fixture ->
            fixture.save(fixture.task)
            val dispatchers = mockDispatchers(Dispatchers.IO, Dispatchers.Main.immediate)
            val socketRoot = File(
                InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
                "ss-${UUID.randomUUID().toString().take(8)}",
            ).apply { check(mkdirs()) }
            val socketApp = spyk(InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application) {
                every { filesDir } returns socketRoot
            }
            val storage = AgentStorage(socketApp, dispatchers)
            check(storage.deviceControlDirectory().mkdirs())
            storage.deviceControlSocketFile().writeText("stale-socket")
            val router = mockk<DeviceCommandRouter> {
                coEvery { execute(any()) } returns Result.Success(DeviceResult.Status(true, false, false, false))
            }
            val server = DeviceSocketServer(storage, router, dispatchers)
            val projects = mockk<ProjectChats> {
                coEvery { runScheduledTurn(fixture.task.cwd, "Check calendar") } coAnswers {
                    LocalSocket().use { client ->
                        client.connect(LocalSocketAddress(storage.deviceControlSocketFile().absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                        client.outputStream.write("""{"id":"req-1","owner":"owner-1","command":"status","args":{}}""".toByteArray() + '\n'.code.toByte())
                        client.outputStream.flush()
                        val line = client.inputStream.bufferedReader().readLine()
                        assertTrue(line.contains(""""ok":true"""))
                    }
                    Result.Success("Bridge connected")
                }
            }
            val schedules = fixture.schedules()
            val runner = fixture.service(schedules, projects, dispatchers = dispatchers, socketServer = server)
            try {
                val claimed = requireNotNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!).assertSuccess())
                assertEquals("completed" to "Bridge connected", runner.execute(claimed).assertSuccess())
            } finally {
                server.close()
                socketRoot.deleteRecursively()
            }
        }
    }
}
