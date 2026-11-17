package com.zoffl.mybot.projects

import io.mockk.every

import kotlinx.serialization.json.jsonObject

import kotlinx.serialization.json.JsonObject

import kotlinx.coroutines.flow.flow

import com.zoffl.mybot.util.captureResult

import com.zoffl.mybot.fixtures.conversationSession

import android.content.Context

import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.stateful.projects.ConversationSessionFactory
import com.zoffl.mybot.stateful.schedule.PromptDispatch
import io.mockk.*
import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import android.app.Application
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import com.zoffl.mybot.gateway.runtime.SessionCommand
import com.zoffl.mybot.gateway.runtime.SessionContent
import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.SessionMessage
import com.zoffl.mybot.gateway.runtime.SessionResponseData
import com.zoffl.mybot.util.appJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ProjectChats

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [37])
@OptIn(ExperimentalCoroutinesApi::class)
class ScheduledPromptTest {
    @Test
    fun runsUseTheSameConversationAsTheSelectedChat() = runTest {
        val fixture = Fixture(testScheduler)
        val ids = mutableListOf<String>()
        val dispatch = mockk<PromptDispatch> {
            every { this@mockk.invoke(any(), any()) } answers {
                ids.add(firstArg())
                Result.Success(secondArg<() -> Boolean>()())
            }
        }
        try {
            runCurrent()
            val selected = fixture.sessions.state.value.chat
            val first = backgroundScope.async { fixture.sessions.runScheduledPrompt("/workspace", "First task", dispatch) }
            runCurrent()
            val firstConnection = fixture.transports.single()
            assertEquals(DisplayPolicy.VirtualOnly, firstConnection.policy)
            firstConnection.ready()
            runCurrent()
            assertEquals(selected.sessionId, ids.single())
            val second = backgroundScope.async { fixture.sessions.runScheduledPrompt("/workspace", "Second task", dispatch) }
            runCurrent()
            assertEquals(1, fixture.transports.size)
            assertFalse(second.isCompleted)
            firstConnection.answer("First answer")
            assertEquals("First answer", first.await().assertSuccess())
            runCurrent()
            assertTrue(firstConnection.closed)
            assertEquals("First answer", fixture.sessions.context(ids.first()).assertSuccess().state.value.chat.messages.last().text)
            assertEquals(2, fixture.transports.size)
            val secondConnection = fixture.transports.last()
            assertEquals(firstConnection.cwd, secondConnection.cwd)
            assertEquals("/workspace", secondConnection.cwd)
            secondConnection.ready()
            runCurrent()
            assertEquals(1, ids.toSet().size)
            secondConnection.answer("Second answer")
            assertEquals("Second answer", second.await().assertSuccess())
            runCurrent()
            assertTrue(secondConnection.closed)
            assertEquals("Second answer", fixture.sessions.context(ids.last()).assertSuccess().state.value.chat.messages.last().text)
            assertEquals(selected.sessionId, fixture.sessions.state.value.chat.sessionId)
            assertEquals("Second answer", fixture.sessions.state.value.chat.messages.last().text)
            assertEquals(1, firstConnection.commands().count { it.type == "clear" })
            assertEquals(1, secondConnection.commands().count { it.type == "clear" })
            fixture.sessions.whenQuiescent { Result.Success(Unit) }.assertSuccess()
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun invalidInputDoesNotOpenOrDispatchAConversation() = runTest {
        val fixture = Fixture(testScheduler)
        var dispatched = false
        try {
            for (prompt in listOf("", " \t\n")) assertEquals("Enter a prompt.", fixture.sessions.runScheduledPrompt("/workspace", prompt, mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers {
                dispatched = true
                Result.Success(true)
            } }).assertFailure())
            for (cwd in listOf("", "relative", "C:\\workspace", "/folder\\child", "/./child", "/folder/../child"))
                assertEquals("Invalid folder path.", fixture.sessions.runScheduledPrompt(cwd, "Task", mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers {
                dispatched = true; Result.Success(true)
            } }).assertFailure())
            assertFalse(dispatched)
            assertTrue(fixture.transports.isEmpty())
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun repeatedSlashesNormalizeBeforeDispatchingThePrompt() = runTest {
        val fixture = Fixture(testScheduler)
        val running = backgroundScope.async { fixture.sessions.runScheduledPrompt("//work///folder/", "Task", mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers {
                val send = secondArg<() -> Boolean>()
                Result.Success(send())
            } }) }
        try {
            runCurrent()
            val connection = fixture.transports.single()
            assertEquals("/work/folder", connection.cwd)
            connection.ready()
            runCurrent()
            connection.answer("Completed")
            assertEquals("Completed", running.await().assertSuccess())
            assertTrue(connection.closed)
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun aDeclinedDispatchRetriesOnVirtualTimeWithoutDuplicatingThePrompt() = runTest {
        val fixture = Fixture(testScheduler)
        var attempts = 0
        val running = backgroundScope.async { fixture.sessions.runScheduledPrompt("/workspace", "Task", mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers {
                val send = secondArg<() -> Boolean>()
                attempts++
            Result.Success(if (attempts == 1) false else send())
            } }) }
        try {
            runCurrent()
            val connection = fixture.transports.single()
            connection.ready()
            runCurrent()
            assertEquals(1, attempts)
            assertTrue(connection.commands().none { it.type == "prompt" })
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, attempts)
            assertEquals(1, connection.commands().count { it.type == "clear" })
            assertEquals(listOf("Task"), connection.commands().filter { it.type == "prompt" }.map { it.message })
            connection.answer("Completed")
            running.await().assertSuccess()
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun historyLoadingFinishesBeforeTheScheduledPromptIsDispatched() = runTest {
        val fixture = Fixture(testScheduler)
        var dispatched = false
        try {
            fixture.sessions.select(null).assertSuccess()
            runCurrent()
            val connection = fixture.transports.single()
            connection.ready(hasOlder = true)
            runCurrent()
            fixture.sessions.loadOlder()
            runCurrent()
            val history = connection.commands().single { it.type == "load_history" }
            assertEquals(DisplayPolicy.PhysicalAllowed, connection.policy)
            val running = backgroundScope.async { fixture.sessions.runScheduledPrompt("/workspace", "Task", mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers {
                val send = secondArg<() -> Boolean>()
                dispatched = true
                Result.Success(send())
            } }) }
            runCurrent()
            assertFalse(dispatched)
            connection.finishHistory(history)
            runCurrent()
            assertFalse(dispatched)
            val scheduledConnection = fixture.transports.last()
            assertTrue(scheduledConnection !== connection)
            assertTrue(connection.closed)
            assertEquals(connection.sessionId, scheduledConnection.sessionId)
            assertEquals(DisplayPolicy.VirtualOnly, scheduledConnection.policy)
            scheduledConnection.ready()
            runCurrent()
            assertTrue(dispatched)
            scheduledConnection.answer("Completed")
            running.await().assertSuccess()
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun aStartupFailureIsReturnedWithoutDispatchingThePrompt() = runTest {
        val fixture = Fixture(testScheduler)
        var dispatched = false
        val running = backgroundScope.async { fixture.sessions.runScheduledPrompt("/workspace", "Task", mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers {
                dispatched = true; Result.Success(true)
            } }) }
        try {
            runCurrent()
            fixture.transports.single().rejectStartup()
            assertEquals("Workspace unavailable", running.await().assertFailure())
            assertFalse(dispatched)
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun aDispatchFailureReleasesTheTurnAndClosesTheConversation() = runTest {
        val fixture = Fixture(testScheduler)
        val running = backgroundScope.async { fixture.sessions.runScheduledPrompt("/workspace", "Task", mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers {
                Result.Failure("Dispatch unavailable")
            } }) }
        try {
            runCurrent()
            val connection = fixture.transports.single()
            connection.ready()
            assertEquals("Dispatch unavailable", running.await().assertFailure())
            assertTrue(connection.commands().none { it.type == "prompt" })
            assertTrue(connection.closed)
            fixture.sessions.whenQuiescent { Result.Success(Unit) }.assertSuccess()
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun nativePromptRejectionIsReturnedEvenWhenTheConversationRemainsReady() = runTest {
        val fixture = Fixture(testScheduler)
        val running = backgroundScope.async { fixture.sessions.runScheduledPrompt("/workspace", "Task", mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers {
                val send = secondArg<() -> Boolean>()
                Result.Success(send())
            } }) }
        try {
            runCurrent()
            val connection = fixture.transports.single()
            connection.ready()
            runCurrent()
            connection.rejectPrompt()
            assertEquals("Prompt was rejected", running.await().assertFailure())
            assertTrue(connection.closed)
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun aFatalAgentEventFailsTheRunInsteadOfReturningAnOldAnswer() = runTest {
        val fixture = Fixture(testScheduler)
        val running = backgroundScope.async { fixture.sessions.runScheduledPrompt("/workspace", "Task", mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers {
                val send = secondArg<() -> Boolean>()
                Result.Success(send())
            } }) }
        try {
            runCurrent()
            val connection = fixture.transports.single()
            connection.ready()
            runCurrent()
            connection.events.send(appJson.encodeToString(SessionEvent(type = "fatal", error = "Agent stopped")))
            assertEquals("Agent stopped", running.await().assertFailure())
            assertTrue(connection.closed)
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun successfulAnswersKeepTheConfiguredCharacterLimit() = runTest {
        val fixture = Fixture(testScheduler)
        val answer = "discarded".repeat(2_000) + "tail"
        val running = backgroundScope.async { fixture.sessions.runScheduledPrompt("/workspace", "Task", mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers {
                val send = secondArg<() -> Boolean>()
                Result.Success(send())
            } }) }
        try {
            runCurrent()
            val connection = fixture.transports.single()
            connection.ready()
            runCurrent()
            connection.answer(answer)
            assertEquals(answer.takeLast(16_384), running.await().assertSuccess())
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun cancellingASubmittedRunClosesItsConversationAndReleasesItsTurn() = runTest {
        val fixture = Fixture(testScheduler)
        val running = backgroundScope.async { fixture.sessions.runScheduledPrompt("/workspace", "Task", mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers {
                val send = secondArg<() -> Boolean>()
                Result.Success(send())
            } }) }
        try {
            runCurrent()
            val connection = fixture.transports.single()
            connection.ready()
            runCurrent()
            assertEquals(1, connection.commands().count { it.type == "prompt" })
            running.cancelAndJoin()
            assertTrue(connection.closed)
            fixture.sessions.whenQuiescent { Result.Success(Unit) }.assertSuccess()
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun aScheduledBotReusesItsOpenChatAndExplicitClearReopensItAfterCompletion() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            runCurrent()
            val bot = fixture.repository.create("Notes", "notes").assertSuccess()
            fixture.sessions.select(bot.id).assertSuccess()
            runCurrent()
            val connection = fixture.transports.single()
            connection.ready(messages = listOf(SessionMessage("assistant", listOf(SessionContent("text", "Previous chat")), id = "previous")))
            runCurrent()
            val id = requireNotNull(fixture.sessions.state.value.chat.sessionId)
            val running = backgroundScope.async {
                fixture.sessions.runScheduledPrompt("/projects/notes", "Scheduled task", mockk<PromptDispatch> {
                    every { this@mockk.invoke(any(), any()) } answers { Result.Success(secondArg<() -> Boolean>()()) }
                })
            }
            runCurrent()
            assertEquals(1, fixture.transports.size)
            assertEquals(listOf("Scheduled task"), fixture.sessions.state.value.chat.messages.map { it.text })
            assertEquals(listOf("clear", "prompt"), connection.commands().filter { it.type in setOf("clear", "prompt") }.map { it.type })
            connection.answer("Scheduled answer")
            running.await().assertSuccess()
            runCurrent()
            assertEquals("Scheduled answer", fixture.sessions.state.value.chat.messages.last().text)
            val clearing = backgroundScope.async { fixture.sessions.control(id, ChatControl.Clear) }
            runCurrent()
            val reopened = fixture.transports.last()
            assertEquals(id, reopened.sessionId)
            reopened.ready()
            assertTrue(clearing.await())
            runCurrent()
            assertTrue(fixture.sessions.state.value.chat.messages.isEmpty())
            assertEquals(id, fixture.sessions.state.value.chat.sessionId)
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun openingABotAfterServiceRestartUsesItsScheduledConversationWithoutClearing() = runTest {
        val fixture = Fixture(testScheduler)
        runCurrent()
        val bot = fixture.repository.create("Notes", "notes").assertSuccess()
        val running = backgroundScope.async {
            fixture.sessions.runScheduledPrompt("/projects/notes", "Task", mockk<PromptDispatch> {
                every { this@mockk.invoke(any(), any()) } answers { Result.Success(secondArg<() -> Boolean>()()) }
            })
        }
        runCurrent()
        val scheduled = fixture.transports.single()
        scheduled.ready()
        runCurrent()
        scheduled.answer("Saved answer")
        running.await().assertSuccess()
        fixture.sessions.close()
        runCurrent()
        val restored = Fixture(testScheduler)
        try {
            restored.sessions.select(bot.id).assertSuccess()
            runCurrent()
            val reopened = restored.transports.single()
            assertEquals(scheduled.sessionId, reopened.sessionId)
            reopened.ready(messages = listOf(SessionMessage("assistant", listOf(SessionContent("text", "Saved answer")), id = "saved-answer")))
            runCurrent()
            assertEquals("Saved answer", restored.sessions.state.value.chat.messages.last().text)
            assertTrue(reopened.commands().none { it.type == "clear" })
        } finally { restored.sessions.close(); runCurrent() }
    }

    @Test
    fun scheduledDispatchWaitsForClearAndClearFailurePreservesHistory() = runTest {
        val fixture = Fixture(testScheduler)
        val running = backgroundScope.async {
            fixture.sessions.runScheduledPrompt("/workspace", "Task", mockk<PromptDispatch> {
                every { this@mockk.invoke(any(), any()) } answers { Result.Success(secondArg<() -> Boolean>()()) }
            })
        }
        try {
            runCurrent()
            val connection = fixture.transports.single()
            connection.acknowledgeClear = false
            connection.ready(messages = listOf(SessionMessage("assistant", listOf(SessionContent("text", "Keep history")), id = "previous")))
            runCurrent()
            assertEquals(1, connection.commands().count { it.type == "clear" })
            assertTrue(connection.commands().none { it.type == "prompt" })
            connection.clearError = "Clear failed"
            connection.respondToClear(connection.commands().single { it.type == "clear" })
            assertEquals("Clear failed", running.await().assertFailure())
            runCurrent()
            assertTrue(connection.commands().none { it.type == "prompt" })
            assertEquals("Keep history", fixture.sessions.state.value.chat.messages.single().text)
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun cancellingAQueuedSchedulePreservesTheRunningChat() = runTest {
        val fixture = Fixture(testScheduler)
        val dispatch = mockk<PromptDispatch> {
            every { this@mockk.invoke(any(), any()) } answers { Result.Success(secondArg<() -> Boolean>()()) }
        }
        try {
            runCurrent()
            val first = backgroundScope.async { fixture.sessions.runScheduledPrompt("/workspace", "First task", dispatch) }
            runCurrent()
            val connection = fixture.transports.single()
            connection.ready()
            runCurrent()
            val displayed = fixture.sessions.state.value.chat.messages
            val queued = backgroundScope.async { fixture.sessions.runScheduledPrompt("/workspace", "Queued task", dispatch) }
            runCurrent()
            queued.cancelAndJoin()
            assertEquals(displayed, fixture.sessions.state.value.chat.messages)
            assertEquals(1, connection.commands().count { it.type == "clear" })
            assertEquals(listOf("First task"), connection.commands().filter { it.type == "prompt" }.map { it.message })
            connection.answer("Completed")
            first.await().assertSuccess()
        } finally { fixture.sessions.close(); runCurrent() }
    }

    private class Fixture(scheduler: TestCoroutineScheduler) {
        private val app = RuntimeEnvironment.getApplication()
        private val storage = AgentStorage(app)
        val repository = StoredProjectRepository(ProjectStore(app, storage = storage), ChatIdentityStore(app), storage)
        private val dispatcher = StandardTestDispatcher(scheduler)
        private val device = DeviceTestOwners(dispatcher).deviceControl
        private val reservations = mockk<AgentHostGateway> { coEvery { protectStorage(any()) } returns Result.Success("storage"); every { releaseStorage(any()) } returns Unit; every { prepareBackup() } returns Result.Success(Unit) }
        val transports = mutableListOf<Transport>()
        val sessions = ProjectChats(repository = repository, host = reservations, registry = ProjectSessionRegistry(createSession = mockk<ConversationSessionFactory> { every { this@mockk.invoke(any()) } answers {
                val location = firstArg<SessionLocation>()
                val cwd = location.cwd
                val transport = Transport(cwd, location.id).also { transports.add(it) }
                conversationSession(origin = location.origin, savedId = location.id, directory = location.directory, cwd = location.cwd, deviceControl = device,
            ioDispatcher = dispatcher,
            host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any()) } coAnswers {
                transport.policy = device.displayPolicy(thirdArg()).assertSuccess()
                Result.Success(run {
                val commandOutput = transport.output
                var resourceClosed = false
                every { events(any()) } returns flow { for (event in transport.events) emit(appJson.parseToJsonElement(event).jsonObject) }
                every { send(any(), any()) } answers {
                    val command = secondArg<JsonObject>()
                    captureResult({ it.message ?: "Could not write to the session." }) {
                        commandOutput.write((command.toString() + "\n").toByteArray())
                        commandOutput.flush()
                        if (command["type"].toString() == "\"clear\"" && transport.acknowledgeClear) transport.respondToClear(appJson.decodeFromString(command.toString()))
                    }
                }
                every { close(any()) } answers {
                    if (!resourceClosed) {
                        resourceClosed = true
                        captureResult("Could not close the session.") {
                transport.close()
                Unit
             }
                    }
                    Unit
                }
                coEvery { awaitClosed(any()) } returns Result.Success(Unit)
                AgentWorkerId("worker")
            })

            }
        })
            } }, dispatcher = dispatcher),  dispatcher = dispatcher)
    }

    private class Transport(val cwd: String, val sessionId: String) {
        val events = Channel<String>(Channel.UNLIMITED)
        val output = ByteArrayOutputStream()
        var closed = false
            private set
        var clearError: String? = null
        var acknowledgeClear = true
        var policy: DisplayPolicy? = null

        fun commands(): List<SessionCommand> = output.toString(Charsets.UTF_8).lineSequence().filter { it.isNotBlank() }
            .map { appJson.decodeFromString<SessionCommand>(it) }.toList()
        fun respondToClear(command: SessionCommand) {
            events.trySend(appJson.encodeToString(SessionEvent(type = "response", id = command.id, command = "clear",
                success = clearError == null, error = clearError, data = nativeState())))
        }
        suspend fun ready(hasOlder: Boolean = false, messages: List<SessionMessage> = emptyList()) {
            val command = commands().first { it.type == "get_messages" }
            events.send(appJson.encodeToString(SessionEvent(type = "response", id = command.id, command = command.type,
                success = true, data = nativeState().copy(messages = messages, historyCursor = if (hasOlder) "older-page" else null, hasOlderMessages = hasOlder))))
        }
        suspend fun finishHistory(command: SessionCommand) {
            events.send(appJson.encodeToString(SessionEvent(type = "response", id = command.id, command = command.type,
                success = true, data = nativeState())))
        }
        suspend fun rejectStartup() {
            events.send(appJson.encodeToString(SessionEvent(type = "fatal", error = "Workspace unavailable")))
        }
        suspend fun rejectPrompt() {
            val command = commands().first { it.type == "prompt" }
            events.send(appJson.encodeToString(SessionEvent(type = "response", id = command.id, command = "prompt",
                success = false, error = "Prompt was rejected")))
        }
        suspend fun answer(text: String) {
            val command = commands().first { it.type == "prompt" }
            events.send(appJson.encodeToString(SessionEvent(type = "response", id = command.id, command = "prompt",
                success = true, data = SessionResponseData(disposition = "accepted"))))
            events.send(appJson.encodeToString(SessionEvent(type = "snapshot", data = nativeState().copy(messages = listOf(
                SessionMessage("user", listOf(SessionContent("text", "Task")), id = "scheduled-user"),
                SessionMessage("assistant", listOf(SessionContent("text", text)), id = "scheduled-answer"))))))
        }
        private fun nativeState() = SessionResponseData(thinkingLevel = "off", activity = "idle", activityMessage = "")
        fun close() { closed = true; events.close() }
    }
}
