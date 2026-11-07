package com.zoffl.mybot.projects

import com.zoffl.mybot.fixtures.conversationSession

import android.content.Context

import com.zoffl.mybot.stateful.schedule.PromptDispatch
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import io.mockk.coEvery
import com.zoffl.mybot.stateful.projects.ConversationSessionFactory
import io.mockk.mockk
import io.mockk.every
import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.assertSuccess
import com.zoffl.mybot.util.assertFailure
import com.zoffl.mybot.gateway.runtime.AgentStorage
import kotlin.IgnorableReturnValue
import android.app.Application
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import org.koin.core.context.GlobalContext
import com.zoffl.mybot.gateway.runtime.AgentConnection
import com.zoffl.mybot.util.appJson
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.UUID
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
    fun scheduledWorkBeforeOpeningABotUsesAFreshSessionWithoutSelectingIt() = runBlocking {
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
            assertNotEquals(connection.id, project.sessionId)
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
            assertEquals(listOf("Saved history"), sessions.state.value.chat.messages.map { it.text })
            assertEquals(2, fixture.connectionCount)
        }
    }

    @Test
    fun manualWorkAndFreshScheduledTurnsRunInOrderWithoutSharingHistory() = runBlocking {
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
            assertFalse(second.isCompleted)
            assertEquals(2, fixture.connectionCount)
            firstConnection.complete(firstCommand)
            first.await()
            assertTrue(firstConnection.closed.isCompleted)
            val secondConnection = fixture.connection()
            val secondCommand = secondConnection.command()
            assertEquals("Second", secondCommand.getValue("message").jsonPrimitive.content)
            assertEquals(DisplayPolicy.VirtualOnly, secondConnection.policy)
            secondConnection.complete(secondCommand)
            second.await()
            assertTrue(secondConnection.closed.isCompleted)
            assertEquals(3, setOf(connection.id, firstConnection.id, secondConnection.id).size)
            assertEquals(setOf("/workspace"), setOf(connection.cwd, firstConnection.cwd, secondConnection.cwd))
            assertEquals(3, fixture.connectionCount)
            fixture.ready(sessions)
            assertEquals(connection.id, sessions.state.value.chat.sessionId)
            assertEquals(listOf("Saved history", "Manual", "Completed"), sessions.state.value.chat.messages.map { it.text })
            assertEquals(listOf("First", "Completed"), sessions.context(firstConnection.id).assertSuccess().state.value.chat.messages.map { it.text })
            assertEquals(listOf("Second", "Completed"), sessions.context(secondConnection.id).assertSuccess().state.value.chat.messages.map { it.text })
            assertFalse(connection.closed.isCompleted)
            assertTrue(sessions.send("Manual again"))
            assertEquals("Manual again", connection.command().getValue("message").jsonPrimitive.content)
            assertEquals(DisplayPolicy.PhysicalAllowed, connection.policy)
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
            assertEquals(ChatPhase.Responding, sessions.state.value.chat.phase)
            connection.complete(manual)
            fixture.ready(sessions)
            assertTrue(sessions.send("Continue"))
        }
    }

    @Test
    fun cancellingAnActiveScheduleClosesItBeforeTheNextFreshTurn() = runBlocking {
        Fixture().use { fixture ->
            val sessions = fixture.sessions()
            sessions.select(null).assertSuccess()
            val manual = fixture.connection()
            fixture.ready(sessions)
            val first = launch { scheduled(sessions, "/workspace", "Cancel me") }
            val firstConnection = fixture.connection()
            firstConnection.command()
            val second = async(start = CoroutineStart.UNDISPATCHED) { scheduled(sessions, "/workspace", "Continue") }
            assertEquals(2, fixture.connectionCount)
            first.cancelAndJoin()
            assertTrue(firstConnection.closed.isCompleted)
            val next = fixture.connection()
            assertEquals(3, setOf(manual.id, firstConnection.id, next.id).size)
            assertEquals(firstConnection.cwd, next.cwd)
            next.complete(next.command())
            second.await()
            assertTrue(next.closed.isCompleted)
            assertFalse(manual.closed.isCompleted)
            fixture.ready(sessions)
            assertEquals(manual.id, sessions.state.value.chat.sessionId)
            assertEquals(listOf("Saved history"), sessions.state.value.chat.messages.map { it.text })
            assertEquals(listOf("Continue", "Completed"), sessions.context(next.id).assertSuccess().state.value.chat.messages.map { it.text })
        }
    }

    @Test
    fun freshSessionsKeepTheirDirectoryMembershipAfterManagerRestart(): Unit = runBlocking {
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
            assertEquals(2, previousIds.size)
            first.close()
            val restarted = fixture.sessions()
            assertEquals(selected, restarted.providerContext().assertSuccess())
            assertEquals(previousIds, fixture.directorySessions("/tmp/bot"))
            val next = async { scheduled(restarted, "/tmp/bot", "Second") }
            val reopened = fixture.connection()
            assertNotEquals(connection.id, reopened.id)
            assertEquals("/tmp/bot", reopened.cwd)
            reopened.complete(reopened.command())
            next.await()
            assertTrue(reopened.closed.isCompleted)
            assertEquals(previousIds + reopened.id, fixture.directorySessions("/tmp/bot"))
            assertEquals(listOf("Second", "Completed"), restarted.context(reopened.id).assertSuccess().state.value.chat.messages.map { it.text })
        }
    }

    @Test
    fun scheduledWorkPinsItsFreshSessionAndPreventsBackup() = runBlocking {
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
            assertNotEquals(id, connection.id)
            assertFalse(connection.closed.isCompleted)
            connection.complete(command)
            run.await()
            sessions.whenQuiescent { Result.Success(Unit) }.assertSuccess()
            assertEquals(id, sessions.state.value.chat.sessionId)
            assertFalse(manual.closed.isCompleted)
            assertTrue(connection.closed.isCompleted)
            assertEquals(listOf("Saved history"), sessions.state.value.chat.messages.map { it.text })
            assertEquals(2, fixture.connectionCount)
        }
    }

    @IgnorableReturnValue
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
        private val reservations = AgentRuntimeReservations()
        private val repository = StoredProjectRepository(ProjectStore(application, AgentStorage(application)),
            ChatIdentityStore(application), AgentStorage(application))
        private val connections = LinkedBlockingQueue<Transport>()
        private val allConnections = mutableListOf<Transport>()
        private var manager: ProjectChats? = null
        val connectionCount get() = synchronized(allConnections) { allConnections.size }

        fun sessions(): ProjectChats =
            ProjectChats(repository = repository, reservations = reservations, registry = ProjectSessionRegistry(createSession = mockk<ConversationSessionFactory> {
                every { this@mockk.invoke(any(), any(), any()) } answers {
                    val id = secondArg<String>()
                    val cwd = thirdArg<String>()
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
                val transport = Transport(id, cwd, deviceControl, history)
                synchronized(allConnections) { allConnections.add(transport) }
                conversationSession(deviceControl = deviceControl, reservations = reservations, ioDispatcher = Dispatchers.IO, openConnection = mockk<suspend (String) -> Result<AgentConnection, String>> { coEvery { this@mockk.invoke(any()) } coAnswers { val owner = firstArg<String>();  Result.Success(transport.connection(owner).also { connections.add(transport) }) } })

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

    private class Transport(val id: String, val cwd: String, private val deviceControl: AndroidDeviceControl, history: List<JsonObject>) : AutoCloseable {
        private val input = PipedInputStream(16_384)
        private val events = PipedOutputStream(input)
        val closed = CompletableDeferred<Unit>()
        private val commands = LinkedBlockingQueue<JsonObject>()
        @Volatile private var messages = history
        private var owner: String? = null
        val policy get() = deviceControl.displayPolicy(checkNotNull(owner)).assertSuccess()

        fun connection(owner: String): AgentConnection {
            this.owner = owner
            return AgentConnection(input, run {
                val line = ByteArrayOutputStream()
                mockk<OutputStream> {
                    every { write(any<Int>()) } answers {
                        val value = firstArg<Int>()
                        synchronized(this@Transport) {
                            if (value == 10) {
                                val command = appJson.parseToJsonElement(line.toString("UTF-8")).jsonObject
                                line.reset()
                                val type = command.getValue("type").jsonPrimitive.content
                                if (type == "get_state" || type == "get_messages") {
                                    event(buildJsonObject {
                                        put("type", "response")
                                        put("id", command.getValue("id"))
                                        put("command", type)
                                        put("success", true)
                                        put("data", state(false))
                                    })
                                } else commands.add(command)
                            } else line.write(value)
                        }; Unit
                    }
                    every { write(any<ByteArray>()) } answers { firstArg<ByteArray>().forEach { write(it.toInt() and 255) } }
                    every { write(any<ByteArray>(), any(), any()) } answers {
                        val bytes = firstArg<ByteArray>(); val offset = secondArg<Int>(); val length = thirdArg<Int>()
                        for (index in offset until offset + length) write(bytes[index].toInt() and 255)
                    }
                    every { flush() } returns Unit
                    every { close() } answers { Unit }
                }
            }, null, shutdown = mockk<() -> Unit> { every { this@mockk.invoke() } answers {  close() } })
        }

        @IgnorableReturnValue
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
            events.write((value.toString() + "\n").toByteArray())
            events.flush()
        }

        override fun close() {
            if (closed.complete(Unit)) {
                owner?.let { deviceControl.unregister(it) }
                events.close()
            }
        }
    }
}
