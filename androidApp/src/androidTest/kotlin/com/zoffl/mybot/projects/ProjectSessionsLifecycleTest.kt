package com.zoffl.mybot.projects

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.runtime.AgentStorage
import kotlin.IgnorableReturnValue
import android.app.Application
import com.zoffl.mybot.runtime.ChatIdentityStore
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ConversationSession
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.runtime.AgentRuntimeReservations
import org.koin.core.context.GlobalContext
import com.zoffl.mybot.runtime.AgentConnection
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.serialization.appJson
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.device.DisplayPolicy

class ProjectSessionsLifecycleTest {
    @Test
    fun scheduledWorkBeforeOpeningABotAssignsItsSessionWithoutSelectingIt() = runBlocking {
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
            assertEquals("/projects/calendar", connection.cwd)
            assertEquals(selected, sessions.providerContext().assertSuccess())
            sessions.select(project.id).assertSuccess()
            fixture.ready(sessions)
            assertEquals(connection.id, sessions.state.value.chat.sessionId)
            assertEquals(listOf("Check meetings", "There is a meeting conflict."), sessions.state.value.chat.messages.map { it.text })
            assertEquals(1, fixture.connectionCount)
        }
    }

    @Test
    fun manualWorkAndTwoScheduledTurnsShareOneConnectionInOrder() = runBlocking {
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
            connection.complete(manual)
            val firstCommand = connection.command()
            assertEquals("First", firstCommand.getValue("message").jsonPrimitive.content)
            assertEquals(DisplayPolicy.VirtualOnly, connection.policy)
            connection.complete(firstCommand)
            first.await()
            val secondCommand = connection.command()
            assertEquals("Second", secondCommand.getValue("message").jsonPrimitive.content)
            assertFalse(connection.closed.isCompleted)
            connection.complete(secondCommand)
            second.await()
            assertEquals(1, fixture.connectionCount)
            assertTrue(sessions.send("Manual again"))
            connection.command()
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
            sessions.send("Manual")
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
    fun cancellingAnActiveScheduleReopensItsSessionForTheNextQueuedTurn() = runBlocking {
        Fixture().use { fixture ->
            val sessions = fixture.sessions()
            sessions.select(null).assertSuccess()
            val firstConnection = fixture.connection()
            fixture.ready(sessions)
            val first = launch { scheduled(sessions, "/workspace", "Cancel me") }
            firstConnection.command()
            val second = async(start = CoroutineStart.UNDISPATCHED) { scheduled(sessions, "/workspace", "Continue") }
            first.cancelAndJoin()
            assertTrue(firstConnection.closed.isCompleted)
            val reopened = fixture.connection()
            assertEquals(firstConnection.id, reopened.id)
            reopened.complete(reopened.command())
            second.await()
            assertFalse(reopened.closed.isCompleted)
        }
    }

    @Test
    fun exactFolderAssignmentsSurviveManagerRestart(): Unit = runBlocking {
        Fixture().use { fixture ->
            val first = fixture.sessions()
            val run = async { scheduled(first, "/tmp/bot", "First") }
            val connection = fixture.connection()
            connection.complete(connection.command())
            run.await()
            first.close()
            val restarted = fixture.sessions()
            val next = async { scheduled(restarted, "/tmp/bot", "Second") }
            val reopened = fixture.connection()
            assertEquals(connection.id, reopened.id)
            assertEquals("/tmp/bot", reopened.cwd)
            reopened.complete(reopened.command())
            next.await()
        }
    }

    @Test
    fun scheduledWorkPinsItsSessionAndPreventsBackupAndClear() = runBlocking {
        Fixture().use { fixture ->
            val sessions = fixture.sessions()
            sessions.select(null).assertSuccess()
            val connection = fixture.connection()
            fixture.ready(sessions)
            val id = sessions.state.value.chat.sessionId
            val run = async { scheduled(sessions, "/workspace", "Wait") }
            val command = connection.command()
            sessions.whenQuiescent { Result.Success("unexpected") }.assertFailure()
            sessions.clear().assertFailure()
            assertEquals(id, sessions.state.value.chat.sessionId)
            assertFalse(connection.closed.isCompleted)
            connection.complete(command)
            run.await()
            sessions.clear().assertSuccess()
            val fresh = fixture.connection()
            assertFalse(fresh.id == id)
        }
    }

    @IgnorableReturnValue
    private suspend fun scheduled(sessions: ProjectSessions, cwd: String, prompt: String) =
        ScheduledSessionRunner(sessions).run(cwd, prompt) { _, send -> Result.Success(send()) }.assertSuccess()

    @Test
    fun theSelectedChatExpiresAfterTheProductionDeadlineAndReopensWithItsIdentity() = runBlocking {
        Fixture().use { fixture ->
            val sessions = fixture.sessions()
            sessions.providerContext().assertSuccess()
            sessions.select(null).assertSuccess()
            val first = fixture.connection()
            fixture.ready(sessions)
            val id = sessions.state.value.chat.sessionId
            val history = sessions.state.value.chat.messages
            assertEquals(1, history.size)
            val deadline = fixture.deadline()
            assertEquals(900_000L, deadline.millis)
            deadline.expire.complete(Unit)
            withTimeout(5_000) { first.closed.await() }
            assertEquals(id, sessions.state.value.chat.sessionId)
            assertEquals(history, sessions.state.value.chat.messages)
            assertEquals(ChatPhase.Ready, sessions.state.value.chat.phase)
            sessions.setUiVisible(true)
            val reopened = fixture.connection()
            fixture.ready(sessions)
            assertEquals(id, reopened.id)
            assertEquals(id, sessions.state.value.chat.sessionId)
            assertEquals(history, sessions.state.value.chat.messages)
            assertFalse(reopened.closed.isCompleted)
        }
    }

    @Test
    fun everyLoadedChatExpiresWhenTheUiIsClosed() = runBlocking {
        Fixture().use { fixture ->
            val sessions = fixture.sessions()
            sessions.providerContext().assertSuccess()
            sessions.setUiVisible(true)
            sessions.select(null).assertSuccess()
            val first = fixture.connection()
            fixture.ready(sessions)
            fixture.projects(sessions).create("Other", "other").assertSuccess()
            val second = fixture.connection()
            fixture.ready(sessions)
            assertTrue(fixture.deadlines.isEmpty())
            sessions.setUiVisible(false)
            val deadlines = listOf(fixture.deadline(), fixture.deadline())
            deadlines.forEach {
                assertEquals(900_000L, it.millis)
                it.expire.complete(Unit)
            }
            withTimeout(5_000) { first.closed.await(); second.closed.await() }
        }
    }

    @Test
    fun reopeningCancelsExpiryAndClosingStartsAFullNewDeadline() = runBlocking {
        Fixture().use { fixture ->
            val sessions = fixture.sessions()
            sessions.providerContext().assertSuccess()
            sessions.select(null).assertSuccess()
            val connection = fixture.connection()
            fixture.ready(sessions)
            val old = fixture.deadline()
            sessions.setUiVisible(true)
            withTimeout(5_000) { old.finished.await() }
            old.expire.complete(Unit)
            assertFalse(connection.closed.isCompleted)
            assertTrue(fixture.deadlines.isEmpty())
            sessions.setUiVisible(false)
            val fresh = fixture.deadline()
            assertEquals(900_000L, fresh.millis)
            assertFalse(connection.closed.isCompleted)
            fresh.expire.complete(Unit)
            withTimeout(5_000) { connection.closed.await() }
        }
    }

    @Test
    fun workCancelsExpiryAndFinishingWhileClosedStartsANewDeadline() = runBlocking {
        Fixture().use { fixture ->
            val sessions = fixture.sessions()
            sessions.providerContext().assertSuccess()
            sessions.select(null).assertSuccess()
            val connection = fixture.connection()
            fixture.ready(sessions)
            val old = fixture.deadline()
            connection.snapshot(busy = true)
            withTimeout(5_000) { sessions.state.first { it.chat.agentBusy } }
            withTimeout(5_000) { old.finished.await() }
            old.expire.complete(Unit)
            assertFalse(connection.closed.isCompleted)
            assertTrue(fixture.deadlines.isEmpty())
            connection.snapshot(busy = false)
            fixture.ready(sessions)
            val fresh = fixture.deadline()
            assertEquals(900_000L, fresh.millis)
            assertFalse(connection.closed.isCompleted)
            fresh.expire.complete(Unit)
            withTimeout(5_000) { connection.closed.await() }
        }
    }

    @Test
    fun closingWhileWorkingWaitsForCompletionBeforeStartingItsDeadline() = runBlocking {
        Fixture().use { fixture ->
            val sessions = fixture.sessions()
            sessions.providerContext().assertSuccess()
            sessions.setUiVisible(true)
            sessions.select(null).assertSuccess()
            val connection = fixture.connection()
            fixture.ready(sessions)
            connection.snapshot(busy = true)
            withTimeout(5_000) { sessions.state.first { it.chat.agentBusy } }
            sessions.setUiVisible(false)
            assertTrue(fixture.deadlines.isEmpty())
            connection.snapshot(busy = false)
            fixture.ready(sessions)
            fixture.deadline().expire.complete(Unit)
            withTimeout(5_000) { connection.closed.await() }
        }
    }

    @Test
    fun modelSelectionKeepsClosedUiWorkActiveUntilItsResponse() = runBlocking {
        Fixture().use { fixture ->
            val sessions = fixture.sessions()
            sessions.providerContext().assertSuccess()
            sessions.setUiVisible(true)
            sessions.select(null).assertSuccess()
            val connection = fixture.connection()
            fixture.ready(sessions)
            val selecting = launch { sessions.selectModel(ModelRef("local", "fixture")).assertSuccess() }
            val command = connection.command()
            assertEquals("set_model", command.getValue("type").jsonPrimitive.content)
            withTimeout(5_000) { sessions.state.first { it.lifecycle == ChatPhase.Responding } }
            sessions.setUiVisible(false)
            assertTrue(sessions.state.value.chat.selectingModel)
            assertTrue(fixture.deadlines.isEmpty())
            assertFalse(connection.closed.isCompleted)
            connection.respond(command)
            selecting.join()
            withTimeout(5_000) { sessions.state.first { it.lifecycle == ChatPhase.Ready } }
            val fresh = fixture.deadline()
            assertEquals(900_000L, fresh.millis)
            fresh.expire.complete(Unit)
            withTimeout(5_000) { connection.closed.await() }
        }
    }

    @Test
    fun historyLoadingKeepsClosedUiWorkActiveUntilItsResponse() = runBlocking {
        Fixture().use { fixture ->
            val sessions = fixture.sessions()
            sessions.providerContext().assertSuccess()
            sessions.setUiVisible(true)
            sessions.select(null).assertSuccess()
            val connection = fixture.connection()
            fixture.ready(sessions)
            connection.snapshot(busy = false, hasOlder = true)
            withTimeout(5_000) { sessions.state.first { it.chat.hasOlderMessages } }
            sessions.setUiVisible(false)
            val old = fixture.deadline()
            sessions.loadOlder()
            val command = connection.command()
            assertEquals("load_history", command.getValue("type").jsonPrimitive.content)
            withTimeout(5_000) { sessions.state.first { it.lifecycle == ChatPhase.Responding } }
            withTimeout(5_000) { old.finished.await() }
            assertTrue(sessions.state.value.chat.loadingHistory)
            assertTrue(fixture.deadlines.isEmpty())
            assertFalse(connection.closed.isCompleted)
            connection.respond(command)
            withTimeout(5_000) { sessions.state.first { it.lifecycle == ChatPhase.Ready } }
            assertFalse(sessions.state.value.chat.loadingHistory)
            val fresh = fixture.deadline()
            assertEquals(900_000L, fresh.millis)
            fresh.expire.complete(Unit)
            withTimeout(5_000) { connection.closed.await() }
        }
    }

    @Test
    fun closingDuringLateRuntimeRetentionReleasesTheOwner() = runBlocking {
        Fixture().use { fixture ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val closed = CompletableDeferred<Unit>()
            val sessions = fixture.sessions {
                entered.complete(Unit)
                release.await()
                AutoCloseable { closed.complete(Unit) }
            }
            sessions.setUiVisible(true)
            withTimeout(5_000) { entered.await() }
            sessions.setUiVisible(false)
            release.complete(Unit)
            withTimeout(5_000) { closed.await() }
        }
    }

    @Test
    fun shuttingDownDuringLateRuntimeRetentionReleasesTheOwner() = runBlocking {
        Fixture().use { fixture ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val closed = CompletableDeferred<Unit>()
            val sessions = fixture.sessions {
                entered.complete(Unit)
                release.await()
                AutoCloseable { closed.complete(Unit) }
            }
            sessions.setUiVisible(true)
            withTimeout(5_000) { entered.await() }
            sessions.close()
            release.complete(Unit)
            withTimeout(5_000) { closed.await() }
        }
    }

    private class Deadline(val millis: Long) {
        val expire = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
    }

    private class Fixture : AutoCloseable {
        private val base = InstrumentationRegistry.getInstrumentation().targetContext
        private val name = "project-lifecycle-${UUID.randomUUID()}"
        private val directory = File(base.cacheDir, name).apply { mkdirs() }
        private val application = object : Application() {
            override fun getFilesDir() = directory
            override fun getNoBackupFilesDir() = directory
            override fun getSharedPreferences(name: String, mode: Int) =
                base.getSharedPreferences("${this@Fixture.name}-$name", mode)
        }
        private val deviceControl = GlobalContext.get().get<DeviceControl>()
        private val reservations = AgentRuntimeReservations()
        private val repository = ProjectRepository(ProjectStore(application, "linux-projects", AgentStorage(application.filesDir)),
            ChatIdentityStore(application), AgentStorage(application.filesDir))
        val deadlines = LinkedBlockingQueue<Deadline>()
        private val connections = LinkedBlockingQueue<Transport>()
        private val allConnections = mutableListOf<Transport>()
        private var manager: ProjectSessions? = null
        val connectionCount get() = synchronized(allConnections) { allConnections.size }

        fun sessions(retain: suspend () -> AutoCloseable = { AutoCloseable {} }): ProjectSessions =
            ProjectSessions(repository, reservations, dispatcher = Dispatchers.IO, retainRuntime = { Result.Success(retain()) }, createSession = { _, id, cwd ->
                val transport = Transport(id, cwd, deviceControl)
                synchronized(allConnections) { allConnections.add(transport) }
                ConversationSession(deviceControl = deviceControl, reservations = reservations, ioDispatcher = Dispatchers.IO) { owner -> Result.Success(transport.connection(owner).also { connections.add(transport) }) }
            }, waitForIdle = { millis ->
                val deadline = Deadline(millis)
                deadlines.add(deadline)
                try { deadline.expire.await() } finally { deadline.finished.complete(Unit) }
            }).also { manager = it }

        fun projects(sessions: ProjectSessions) = ProjectManager(sessions, repository) { Result.Success(Unit) }

        fun commands(sessions: ProjectSessions) = ProjectCommands(projects(sessions))

        suspend fun connection(): Transport = withContext(Dispatchers.IO) {
            checkNotNull(connections.poll(5, TimeUnit.SECONDS)) { "No chat connection opened." }
        }

        suspend fun deadline(): Deadline = withContext(Dispatchers.IO) {
            checkNotNull(deadlines.poll(5, TimeUnit.SECONDS)) { "No idle deadline started." }
        }

        suspend fun ready(sessions: ProjectSessions) {
            withTimeout(5_000) { sessions.state.first { it.chat.phase == ChatPhase.Ready && !it.chat.agentBusy } }
        }

        override fun close() {
            manager?.close()
            synchronized(allConnections) { allConnections.forEach { it.close() } }
            listOf("linux-projects", "agent-environment").forEach {
                application.getSharedPreferences(it, 0).edit().clear().commit()
            }
            directory.deleteRecursively()
        }
    }

    private class Transport(val id: String, val cwd: String, private val deviceControl: DeviceControl) : AutoCloseable {
        private val input = PipedInputStream(16_384)
        private val events = PipedOutputStream(input)
        val closed = CompletableDeferred<Unit>()
        private val commands = LinkedBlockingQueue<JsonObject>()
        private var owner: String? = null
        val policy get() = deviceControl.displayPolicy(checkNotNull(owner)).assertSuccess()

        fun connection(owner: String): AgentConnection {
            this.owner = owner
            return AgentConnection(input, object : OutputStream() {
                private val line = ByteArrayOutputStream()
                override fun write(value: Int) {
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
                }
            }, null) { close() }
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

        fun complete(command: JsonObject) = event(buildJsonObject {
            put("type", "response")
            put("id", command.getValue("id"))
            put("command", "prompt")
            put("success", true)
            put("data", buildJsonObject { put("disposition", "handled") })
        })

        fun finish(command: JsonObject, prompt: String, answer: String) {
            event(buildJsonObject {
                put("type", "response")
                put("id", command.getValue("id"))
                put("command", "prompt")
                put("success", true)
                put("data", buildJsonObject { put("disposition", "accepted") })
            })
            event(buildJsonObject {
                put("type", "snapshot")
                put("data", JsonObject(state(false).toMutableMap().apply {
                    put("messages", JsonArray(listOf(
                        buildJsonObject { put("id", "scheduled-user"); put("role", "user"); put("content", prompt) },
                        buildJsonObject { put("id", "scheduled-answer"); put("role", "assistant"); put("content", answer) },
                    )))
                }))
            })
        }

        fun snapshot(busy: Boolean, hasOlder: Boolean = false) = event(buildJsonObject {
            put("type", "snapshot")
            put("data", state(busy, hasOlder))
        })

        private fun state(busy: Boolean, hasOlder: Boolean = false) = buildJsonObject {
            put("messages", JsonArray(listOf(buildJsonObject {
                put("role", "user")
                put("id", "saved-message")
                put("content", JsonArray(listOf(buildJsonObject {
                    put("type", "text")
                    put("text", "Saved history")
                })))
            })))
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
