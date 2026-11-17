package com.zoffl.mybot.projects

import com.zoffl.mybot.fixtures.conversationSession


import com.zoffl.mybot.stateful.schedule.PromptDispatch
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import io.mockk.coEvery
import com.zoffl.mybot.stateful.projects.ConversationSessionFactory
import com.zoffl.mybot.stateful.projects.SessionLocation
import io.mockk.mockk
import io.mockk.every
import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.gateway.runtime.AgentStorage
import android.app.Application
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import org.koin.core.context.GlobalContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.projects.FolderSessionIds
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.service.projects.ProjectCommands
import com.zoffl.mybot.stateful.projects.ProjectManager
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ProjectChats

class ProjectSessionRegistryLifecycleTest {
    @Test
    fun scheduledWorkBeforeOpeningABotUsesItsActiveChatWithoutSelectingIt() = runBlocking {
        Fixture().use { fixture ->
            val sessions = fixture.sessions()
            val selected = sessions.providerContext().assertSuccess()
            fixture.commands(sessions).command(buildJsonObject {
                put("operation", "create")
                put("name", "Calendar")
                put("folder", "calendar")
            }).assertSuccess()
            val run = async { scheduled(sessions, "/projects//calendar/", "Check meetings") }
            val connection = fixture.connection()
            connection.finish(connection.command(), "Check meetings", "There is a meeting conflict.")
            run.await()
            val project = sessions.state.value.projects.projects.single()
            assertEquals(connection.id, project.sessionId)
            assertEquals(1, connection.clearCount)
            assertEquals("/projects/calendar", connection.cwd)
            assertTrue(connection.closed.isCompleted)
            assertEquals(selected, sessions.providerContext().assertSuccess())
            assertEquals(listOf("Check meetings", "There is a meeting conflict."),
                sessions.context(connection.id).assertSuccess().state.value.chat.messages.map { it.text })
            sessions.select(project.id).assertSuccess()
            val manual = fixture.connection()
            fixture.ready(sessions)
            assertEquals(project.sessionId, manual.id)
            assertEquals(project.sessionId, sessions.state.value.chat.sessionId)
            assertEquals(listOf("Check meetings", "There is a meeting conflict."), sessions.state.value.chat.messages.map { it.text })
            assertEquals(0, manual.clearCount)
            assertEquals(2, fixture.connectionCount)
        }
    }

    @Test
    fun manualWorkAndScheduledTurnsUseOneChatAndClearAtEachScheduledStart() = runBlocking {
        Fixture().use { fixture ->
            val sessions = fixture.sessions()
            sessions.select(null).assertSuccess()
            val connection = fixture.connection()
            fixture.ready(sessions)
            assertTrue(sessions.send("Manual"))
            val manual = connection.command()
            val first = async(start = CoroutineStart.UNDISPATCHED) { scheduled(sessions, "/workspace", "First") }
            val second = async(start = CoroutineStart.UNDISPATCHED) { scheduled(sessions, "/workspace", "Second") }
            assertFalse(sessions.send("Cannot overlap"))
            assertEquals(1, fixture.connectionCount)
            connection.complete(manual)
            val firstConnection = fixture.connection()
            val firstCommand = firstConnection.command()
            assertEquals("First", firstCommand.getValue("message").jsonPrimitive.content)
            assertEquals(DisplayPolicy.VirtualOnly, firstConnection.policy)
            assertEquals(connection.id, firstConnection.id)
            assertTrue(connection.closed.isCompleted)
            assertEquals(1, firstConnection.clearCount)
            assertFalse(second.isCompleted)
            assertEquals(2, fixture.connectionCount)
            firstConnection.complete(firstCommand)
            first.await()
            assertTrue(firstConnection.closed.isCompleted)
            val secondConnection = fixture.connection()
            val secondCommand = secondConnection.command()
            assertEquals("Second", secondCommand.getValue("message").jsonPrimitive.content)
            assertEquals(DisplayPolicy.VirtualOnly, secondConnection.policy)
            assertEquals(firstConnection.id, secondConnection.id)
            assertEquals(1, secondConnection.clearCount)
            secondConnection.complete(secondCommand)
            second.await()
            assertTrue(secondConnection.closed.isCompleted)
            assertEquals(setOf("/workspace"), setOf(connection.cwd, firstConnection.cwd, secondConnection.cwd))
            assertEquals(3, fixture.connectionCount)
            fixture.ready(sessions)
            assertEquals(connection.id, sessions.state.value.chat.sessionId)
            assertEquals(listOf("Second", "Completed"), sessions.context(secondConnection.id).assertSuccess().state.value.chat.messages.map { it.text })
            assertTrue(sessions.send("Manual again"))
            val resumed = fixture.connection()
            val resumedCommand = resumed.command()
            assertEquals("Manual again", resumedCommand.getValue("message").jsonPrimitive.content)
            assertEquals(connection.id, resumed.id)
            assertEquals(0, resumed.clearCount)
            assertEquals(DisplayPolicy.PhysicalAllowed, resumed.policy)
            resumed.complete(resumedCommand)
            withTimeout(5_000) { sessions.state.first { it.chat.messages.size == 4 } }
            assertEquals(listOf("Second", "Completed", "Manual again", "Completed"), sessions.state.value.chat.messages.map { it.text })
        }
    }

    @Test
    fun cancellingAQueuedScheduleLeavesTheManualTurnRunning() = runBlocking {
        Fixture().use { fixture ->
            val sessions = fixture.sessions()
            sessions.select(null).assertSuccess()
            val connection = fixture.connection()
            fixture.ready(sessions)
            assertTrue(sessions.send("Manual"))
            val manual = connection.command()
            val waiting = launch(start = CoroutineStart.UNDISPATCHED) { scheduled(sessions, "/workspace", "Cancelled") }
            waiting.cancelAndJoin()
            assertFalse(connection.closed.isCompleted)
            assertEquals(0, connection.clearCount)
            assertEquals(ChatPhase.Responding, sessions.state.value.chat.phase)
            connection.complete(manual)
            fixture.ready(sessions)
            assertTrue(sessions.send("Continue"))
        }
    }

    @Test
    fun cancellingAnActiveScheduleClosesItBeforeTheNextTurnInTheSameChat() = runBlocking {
        Fixture().use { fixture ->
            val sessions = fixture.sessions()
            sessions.select(null).assertSuccess()
            val manual = fixture.connection()
            fixture.ready(sessions)
            val first = launch { scheduled(sessions, "/workspace", "Cancel me") }
            val firstConnection = fixture.connection()
            firstConnection.command()
            assertTrue(manual.closed.isCompleted)
            assertEquals(1, firstConnection.clearCount)
            val second = async(start = CoroutineStart.UNDISPATCHED) { scheduled(sessions, "/workspace", "Continue") }
            assertEquals(2, fixture.connectionCount)
            first.cancelAndJoin()
            assertTrue(firstConnection.closed.isCompleted)
            val next = fixture.connection()
            assertEquals(1, setOf(manual.id, firstConnection.id, next.id).size)
            assertEquals(firstConnection.cwd, next.cwd)
            next.complete(next.command())
            assertEquals(1, next.clearCount)
            second.await()
            assertTrue(next.closed.isCompleted)
            fixture.ready(sessions)
            assertEquals(manual.id, sessions.state.value.chat.sessionId)
            assertEquals(listOf("Continue", "Completed"), sessions.state.value.chat.messages.map { it.text })
            assertEquals(listOf("Continue", "Completed"), sessions.context(next.id).assertSuccess().state.value.chat.messages.map { it.text })
        }
    }

    @Test
    fun activeChatKeepsItsDirectoryMembershipAfterManagerRestart(): Unit = runBlocking {
        Fixture().use { fixture ->
            val first = fixture.sessions()
            val selected = first.providerContext().assertSuccess()
            val run = async { scheduled(first, "/tmp/bot", "First") }
            val connection = fixture.connection()
            connection.complete(connection.command())
            run.await()
            assertTrue(connection.closed.isCompleted)
            val previousIds = fixture.directorySessions("/tmp/bot")
            assertTrue(connection.id in previousIds)
            assertEquals(1, previousIds.size)
            first.close()
            val restarted = fixture.sessions()
            assertEquals(selected, restarted.providerContext().assertSuccess())
            assertEquals(previousIds, fixture.directorySessions("/tmp/bot"))
            val next = async { scheduled(restarted, "/tmp/bot", "Second") }
            val reopened = fixture.connection()
            assertEquals(connection.id, reopened.id)
            assertEquals("/tmp/bot", reopened.cwd)
            reopened.complete(reopened.command())
            next.await()
            assertTrue(reopened.closed.isCompleted)
            assertEquals(previousIds, fixture.directorySessions("/tmp/bot"))
            assertEquals(listOf("Second", "Completed"), restarted.context(reopened.id).assertSuccess().state.value.chat.messages.map { it.text })
        }
    }

    @Test
    fun scheduledWorkPinsItsActiveChatAndPreventsBackup() = runBlocking {
        Fixture().use { fixture ->
            val sessions = fixture.sessions()
            sessions.select(null).assertSuccess()
            val manual = fixture.connection()
            fixture.ready(sessions)
            val id = sessions.state.value.chat.sessionId
            val run = async { scheduled(sessions, "/workspace", "Wait") }
            val connection = fixture.connection()
            val command = connection.command()
            sessions.whenQuiescent { Result.Success("unexpected") }.assertFailure()
            assertEquals(id, sessions.state.value.chat.sessionId)
            assertEquals(id, connection.id)
            assertFalse(connection.closed.isCompleted)
            connection.complete(command)
            run.await()
            sessions.whenQuiescent { Result.Success(Unit) }.assertSuccess()
            assertEquals(id, sessions.state.value.chat.sessionId)
            assertTrue(manual.closed.isCompleted)
            assertTrue(connection.closed.isCompleted)
            assertEquals(listOf("Wait", "Completed"), sessions.state.value.chat.messages.map { it.text })
            assertEquals(2, fixture.connectionCount)
        }
    }

    @Test
    fun differentBotsCanHaveActiveChatsAtTheSameTime() = runBlocking {
        Fixture().use { fixture ->
            val sessions = fixture.sessions()
            sessions.providerContext().assertSuccess()
            for (name in listOf("calendar", "notes")) {
                fixture.commands(sessions).command(buildJsonObject {
                    put("operation", "create")
                    put("name", name)
                    put("folder", name)
                }).assertSuccess()
            }
            val calendar = async { scheduled(sessions, "/projects/calendar", "Check calendar") }
            val notes = async { scheduled(sessions, "/projects/notes", "Read notes") }
            val connections = List(2) { fixture.connection() }.associateBy { it.cwd }
            val calendarConnection = connections.getValue("/projects/calendar")
            val notesConnection = connections.getValue("/projects/notes")
            val calendarCommand = calendarConnection.command()
            val notesCommand = notesConnection.command()
            assertNotEquals(calendarConnection.id, notesConnection.id)
            assertFalse(calendarConnection.closed.isCompleted)
            assertFalse(notesConnection.closed.isCompleted)
            assertEquals(1, calendarConnection.clearCount)
            assertEquals(1, notesConnection.clearCount)
            calendarConnection.complete(calendarCommand)
            notesConnection.complete(notesCommand)
            calendar.await()
            notes.await()
            assertEquals(listOf("Check calendar", "Completed"), sessions.context(calendarConnection.id).assertSuccess().state.value.chat.messages.map { it.text })
            assertEquals(listOf("Read notes", "Completed"), sessions.context(notesConnection.id).assertSuccess().state.value.chat.messages.map { it.text })
        }
    }

    private suspend fun scheduled(sessions: ProjectChats, cwd: String, prompt: String) =
        sessions.runScheduledPrompt(cwd, prompt, mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers { Result.Success(secondArg<() -> Boolean>()()) } }).assertSuccess()

    private class Fixture {
        private val base = InstrumentationRegistry.getInstrumentation().targetContext
        private val name = "project-lifecycle-${UUID.randomUUID()}"
        private val directory = File(base.cacheDir, name).apply { mkdirs() }
        private val application = mockk<Application> {
            every { filesDir } returns directory
            every { noBackupFilesDir } returns directory
            every { getSharedPreferences(any(), any()) } answers {
                base.getSharedPreferences("${this@Fixture.name}-${firstArg<String>()}", secondArg())
            }
        }
        private val deviceControl = GlobalContext.get().get<AndroidDeviceControl>()
        private val host = mockk<AgentHostGateway> {
            every { prepareBackup() } returns Result.Success(Unit)
            coEvery { protectStorage(any()) } returns Result.Success("storage")
            every { releaseStorage(any()) } returns Unit
        }
        private val repository = StoredProjectRepository(ProjectStore(application, AgentStorage(application)),
            ChatIdentityStore(application), AgentStorage(application))
        private val connections = LinkedBlockingQueue<Transport>()
        private val allConnections = mutableListOf<Transport>()
        private val histories = ConcurrentHashMap<String, List<JsonObject>>()
        private var manager: ProjectChats? = null
        val connectionCount get() = synchronized(allConnections) { allConnections.size }

        fun sessions(): ProjectChats =
            ProjectChats(repository = repository, host = host, registry = ProjectSessionRegistry(createSession = mockk<ConversationSessionFactory> {
                every { this@mockk.invoke(any()) } answers {
                    val location = firstArg<SessionLocation>()
                    val id = location.id
                    val cwd = location.cwd
                val projects = repository.state.value
                val manual = id == projects.chatSessionId.assertSuccess() || projects.projects.any { it.sessionId == id }
                val history = if (manual) listOf(buildJsonObject {
                    put("role", "user")
                    put("id", "saved-message")
                    put("content", JsonArray(listOf(buildJsonObject {
                        put("type", "text")
                        put("text", "Saved history")
                    })))
                }) else emptyList()
                histories.putIfAbsent(id, history)
                val transport = Transport(id, cwd, deviceControl, histories)
                synchronized(allConnections) { allConnections.add(transport) }
                coEvery { host.open(id, cwd, any(), any(), any()) } coAnswers {
                    synchronized(allConnections) {
                        assertTrue(allConnections.filter { it.id == id && it !== transport }.all { it.closed.isCompleted })
                    }
                    Result.Success(transport.connection(host, thirdArg()).also { connections.add(transport) })
                }
                conversationSession(origin = location.origin, deviceControl = deviceControl, host = host, ioDispatcher = Dispatchers.IO,
                    savedId = id, directory = location.directory, cwd = cwd)

                }
            }, dispatcher = Dispatchers.IO),  dispatcher = Dispatchers.IO).also { manager = it }

        fun projects(sessions: ProjectChats) = ProjectManager(sessions, repository, deleteScheduledDirectory = mockk<ScheduleTasks> { coEvery { this@mockk.deleteForDirectory(any()) } coAnswers {  Result.Success(Unit) } })

        fun commands(sessions: ProjectChats) = ProjectCommands(projects(sessions))

        fun directorySessions(cwd: String) = FolderSessionIds(AgentStorage(application).sessions).within(cwd).assertSuccess().toSet()

        suspend fun connection(): Transport = withContext(Dispatchers.IO) {
            checkNotNull(connections.poll(5, TimeUnit.SECONDS)) { "No chat connection opened." }
        }

        suspend fun ready(sessions: ProjectChats) {
            withTimeout(5_000) { sessions.state.first { it.chat.phase == ChatPhase.Ready && !it.chat.agentBusy } }
        }

        suspend fun <T> use(action: suspend (Fixture) -> T): T = try { action(this) } finally { close() }

        suspend fun close() {
            manager?.close()
            synchronized(allConnections) { allConnections.forEach { it.close() } }
            listOf("linux-projects", "agent-environment").forEach {
                application.getSharedPreferences(it, 0).edit().clear().commit()
            }
            directory.deleteRecursively()
        }
    }

    private class Transport(val id: String, val cwd: String, private val deviceControl: AndroidDeviceControl, private val histories: MutableMap<String, List<JsonObject>>) : AutoCloseable {
        private val events = Channel<JsonObject>(Channel.UNLIMITED)
        val closed = CompletableDeferred<Unit>()
        private val commands = LinkedBlockingQueue<JsonObject>()
        private var messages: List<JsonObject>
            get() = histories.getValue(id)
            set(value) { histories[id] = value }
        private val commandTypes = mutableListOf<String>()
        private var owner: String? = null
        val policy get() = deviceControl.displayPolicy(checkNotNull(owner)).assertSuccess()
        val clearCount get() = synchronized(events) { commandTypes.count { it == "clear" } }

        fun connection(host: AgentHostGateway, owner: String): AgentWorkerId {
            this.owner = owner
            val worker = AgentWorkerId(UUID.randomUUID().toString())
            every { host.events(worker) } returns events.receiveAsFlow()
            every { host.send(worker, any()) } answers {
                val command = secondArg<JsonObject>()
                val type = command.getValue("type").jsonPrimitive.content
                synchronized(events) { commandTypes.add(type) }
                if (type == "get_state" || type == "get_messages") {
                    event(buildJsonObject {
                        put("type", "response")
                        put("id", command.getValue("id"))
                        put("command", type)
                        put("success", true)
                        put("data", state(false))
                    })
                } else if (type == "clear") {
                    messages = emptyList()
                    respond(command)
                } else commands.add(command)
                Result.Success(Unit)
            }
            every { host.close(worker) } answers { close() }
            coEvery { host.awaitClosed(worker) } coAnswers { closed.await(); Result.Success(Unit) }
            return worker
        }

        suspend fun command(): JsonObject = withContext(Dispatchers.IO) {
            checkNotNull(commands.poll(5, TimeUnit.SECONDS)) { "No chat command arrived." }
        }

        fun respond(command: JsonObject) = event(buildJsonObject {
            put("type", "response")
            put("id", command.getValue("id"))
            put("command", command.getValue("type"))
            put("success", true)
            put("data", state(false))
        })

        fun complete(command: JsonObject) = finish(command, command.getValue("message").jsonPrimitive.content, "Completed")

        fun finish(command: JsonObject, prompt: String, answer: String) = synchronized(events) {
            val id = command.getValue("id").jsonPrimitive.content
            messages = messages + listOf(
                buildJsonObject { put("id", "scheduled-user:$id"); put("role", "user"); put("content", prompt) },
                buildJsonObject { put("id", "scheduled-answer:$id"); put("role", "assistant"); put("content", answer) },
            )
            event(buildJsonObject {
                put("type", "response")
                put("id", command.getValue("id"))
                put("command", "prompt")
                put("success", true)
                put("data", buildJsonObject { put("disposition", "accepted") })
            })
            event(buildJsonObject {
                put("type", "snapshot")
                put("data", state(false))
            })
        }

        fun snapshot(busy: Boolean, hasOlder: Boolean = false) = event(buildJsonObject {
            put("type", "snapshot")
            put("data", state(busy, hasOlder))
        })

        private fun state(busy: Boolean, hasOlder: Boolean = false) = buildJsonObject {
            put("messages", JsonArray(messages))
            if (hasOlder) put("historyCursor", "earlier") else put("historyCursor", JsonNull)
            put("hasOlderMessages", hasOlder)
            put("isStreaming", busy)
            put("isBusy", busy)
            put("thinkingLevel", "off")
            put("activity", if (busy) "working" else "idle")
            put("activityMessage", "")
        }

        private fun event(value: JsonObject) = synchronized(events) {
            check(events.trySend(value).isSuccess)
        }

        override fun close() {
            if (closed.complete(Unit)) {
                owner?.let { deviceControl.unregister(it) }
                events.close()
            }
        }
    }
}
