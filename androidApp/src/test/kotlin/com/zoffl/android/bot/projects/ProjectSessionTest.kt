package com.zoffl.android.bot.projects

import android.app.Application
import android.content.Context
import com.zoffl.android.bot.DeviceTestOwners
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.LinuxProcessId
import com.zoffl.android.bot.gateway.runtime.LinuxProcesses
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.ConversationOrigin
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.stateful.projects.ProjectSession
import com.zoffl.android.bot.stateful.projects.SessionAvailability
import com.zoffl.android.bot.stateful.projects.SessionLocation
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ProjectSessionTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun openingAProjectSessionCreatesWorkspaceUnderProjectsDirectory() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = mockDispatchers(dispatcher)
        val storage = AgentStorage(mockk<Context> { every { filesDir } returns temporary.root }, dispatchers)
        val process = LinuxProcessId(UUID.randomUUID())
        val output = Channel<Result<String?, String>>(Channel.UNLIMITED)
        val diagnostics = Channel<Result<String?, String>>(Channel.UNLIMITED)
        val commands = mutableListOf<JsonObject>()
        val processes = mockk<LinuxProcesses> {
            coEvery { openHost() } returns Result.Success(process)
            coEvery { nextLine(process) } coAnswers { output.receive() }
            coEvery { nextDiagnostic(process) } coAnswers { diagnostics.receive() }
            coEvery { send(process, any(), false) } coAnswers {
                val parsed = appJson.parseToJsonElement(secondArg()).jsonObject
                commands.add(parsed)
                if (parsed.getValue("type").jsonPrimitive.content == "close") {
                    val closed = buildJsonObject {
                        put("sessionId", parsed.getValue("sessionId").jsonPrimitive.content)
                        putJsonObject("event") { put("type", "closed") }
                    }
                    output.trySend(Result.Success(closed.toString()))
                }
                Result.Success(Unit)
            }
            coEvery { release(process) } returns Result.Success(Unit)
        }
        val host = AgentHostGateway(processes, storage, dispatchers)
        val device = DeviceTestOwners(dispatcher).deviceControl
        val store = mockk<ProjectStore> { coEvery { readInstructions(any()) } returns Result.Success(null) }
        val sessionId = UUID.randomUUID().toString()
        val folder = "project-workspace-$sessionId"
        val strayRelative = File(folder)
        val session = ProjectSession(host, device, store, dispatchers, SessionLocation(sessionId, "/projects/$folder", ConversationOrigin.Bot))
        try {
            session.open().assertSuccess()
            runCurrent()
            assertNull(session.state.value.chat.data.error)
            assertFalse(strayRelative.exists())
            assertTrue(File(storage.projectsDirectory(), folder).isDirectory)
            assertTrue(File(storage.sessionsDirectory(), sessionId).isDirectory)
            val openCommand = commands.single { it.getValue("type").jsonPrimitive.content == "open" }
            assertEquals("/projects/$folder", openCommand.getValue("cwd").jsonPrimitive.content)
            assertEquals(sessionId, openCommand.getValue("sessionId").jsonPrimitive.content)
        } finally {
            session.unload().assertSuccess()
            runCurrent()
            strayRelative.deleteRecursively()
        }
    }

    @Test
    fun historyIsEmptyOnlyAfterTheWorkerConfirmsThereAreNoMessagesOrOlderPages() = runTest {
        val fixture = ProjectSessionTestFixture(testScheduler, finishStartupAutomatically = false)
        val session = fixture.session
        try {
            assertFalse(session.state.value.hasConfirmedEmptyHistory)
            session.open().assertSuccess()
            runCurrent()
            assertFalse(session.state.value.hasConfirmedEmptyHistory)

            fixture.ready(fixture.snapshot(historyCursor = "older", hasOlderMessages = true))
            runCurrent()
            assertFalse(session.state.value.hasConfirmedEmptyHistory)
            val recent = fixture.textMessage("assistant", "Recent", "recent")
            fixture.ready(fixture.snapshot(messages = listOf(recent)))
            runCurrent()
            assertFalse(session.state.value.hasConfirmedEmptyHistory)

            session.clear().assertSuccess()
            assertTrue(session.state.value.hasConfirmedEmptyHistory)
            session.unload().assertSuccess()
            runCurrent()
            assertFalse(session.state.value.hasConfirmedEmptyHistory)
        } finally {
            session.retire().assertSuccess()
        }
    }

    @Test
    fun aBackupReservationBlocksCommandsUntilReleasedAndCannotStartDuringAResponse() = runTest {
        val fixture = ProjectSessionTestFixture(testScheduler)
        val session = fixture.session
        val question = ChatPrompt("Question", emptyList())
        try {
            assertTrue(session.reserveBackup())
            try {
                session.open().assertFailure()
                session.send(question).assertFailure()
                session.steer(question).assertFailure()
                session.loadOlder().assertFailure()
                session.clear().assertFailure()
                session.runScheduledTurn(question.text).assertFailure()
                assertTrue(fixture.commands.isEmpty())
            } finally {
                session.releaseBackup()
            }
            session.open().assertSuccess()
            runCurrent()
            fixture.failedCommand = "prompt"
            session.send(question).assertFailure()
            fixture.failedCommand = null
            session.send(question).assertSuccess()
            runCurrent()
            assertFalse(session.reserveBackup())
            val sent = fixture.textMessage("user", question.text, "sent")
            val answer = fixture.textMessage("assistant", "Answer", "answer")
            fixture.ready(fixture.snapshot(messages = listOf(sent, answer)))
            runCurrent()
            assertTrue(session.reserveBackup())
            session.releaseBackup()
        } finally {
            session.retire().assertSuccess()
        }
    }

    @Test
    fun aPendingClearBlocksCompetingWorkAndReleasesAdmissionAfterItsReply() = runTest {
        val fixture = ProjectSessionTestFixture(testScheduler).apply { holdClearReply = true }
        val session = fixture.session
        val clearing = backgroundScope.async { session.clear() }
        try {
            runCurrent()
            val prompt = ChatPrompt("After clear", emptyList())
            session.send(prompt).assertFailure()
            session.steer(prompt).assertFailure()
            session.loadOlder().assertFailure()
            session.stop().assertFailure()
            assertFalse(session.reserveBackup())
            assertFalse(clearing.isCompleted)
            fixture.ready()
            fixture.reply("clear")
            clearing.await().assertSuccess()
            assertTrue(session.reserveBackup())
            session.releaseBackup()
            session.send(prompt).assertSuccess()
            assertEquals(1, fixture.commands.count { it == "clear" })
        } finally {
            clearing.cancelAndJoin()
            session.retire().assertSuccess()
        }
    }

    @Test
    fun aFailedHistoryRequestReleasesItsReservation() = runTest {
        val fixture = ProjectSessionTestFixture(testScheduler, finishStartupAutomatically = false)
        val session = fixture.session
        val loading = backgroundScope.async { session.loadOlder() }
        try {
            runCurrent()
            assertFalse(session.reserveBackup())
            val recent = fixture.textMessage("assistant", "Recent", "recent")
            fixture.failedCommand = "load_history"
            fixture.ready(fixture.snapshot(messages = listOf(recent), historyCursor = "recent", hasOlderMessages = true))
            loading.await().assertFailure()
            runCurrent()
            assertFalse(session.state.value.chat.data.loadingHistory)
            assertTrue(session.reserveBackup())
            session.releaseBackup()
            fixture.failedCommand = null
            session.loadOlder().assertSuccess()
            fixture.reply("load_history")
            runCurrent()
            assertEquals(2, fixture.commands.count { it == "load_history" })
        } finally {
            loading.cancelAndJoin()
            session.retire().assertSuccess()
        }
    }

    @Test
    fun suspendingAdmissionCancelsScheduledWorkAndAllowsAConversationAfterResume() = runTest {
        val fixture = ProjectSessionTestFixture(testScheduler)
        val session = fixture.session
        val scheduled = backgroundScope.async { session.runScheduledTurn("Question") }
        try {
            runCurrent()
            assertFalse(session.reserveBackup())
            assertFalse(scheduled.isCompleted)
            session.suspendAdmission()
            scheduled.await().assertFailure()
            runCurrent()
            assertEquals(SessionAvailability.Suspended, session.state.value.availability)
            session.open().assertFailure()
            session.resumeAdmission()
            session.resumeAdmission()
            session.open().assertSuccess()
            assertEquals(SessionAvailability.Open, session.state.value.availability)
        } finally {
            scheduled.cancelAndJoin()
            session.retire().assertSuccess()
        }
    }

    @Test
    fun aScheduledTurnReportsWorkerFailureAndNeverSendsTheSameTurnAgain() = runTest {
        val fixture = ProjectSessionTestFixture(testScheduler)
        val session = fixture.session
        val run = backgroundScope.async { session.runScheduledTurn("Question") }
        try {
            runCurrent()
            assertFalse(run.isCompleted)
            val failure = "The worker stopped during the turn"
            fixture.fail(failure)
            assertEquals(failure, run.await().assertFailure())
            assertEquals(1, fixture.commands.count { it == "prompt" })
            assertEquals(0, session.state.value.scheduled)
            assertFalse(session.state.value.loaded)
        } finally {
            run.cancelAndJoin()
            session.retire().assertSuccess()
        }
    }

    @Test
    fun scheduledWorkAllowsSteerAndStopButRejectsConcurrentSendAndClear() = runTest {
        val fixture = ProjectSessionTestFixture(testScheduler)
        val session = fixture.session
        val scheduled = backgroundScope.async { session.runScheduledTurn("Scheduled question") }
        try {
            runCurrent()
            assertEquals(1, session.state.value.scheduled)
            assertEquals("The conversation has queued work.", session.send(ChatPrompt("Another question", emptyList())).assertFailure())
            assertEquals("The conversation has queued work.", session.clear().assertFailure())
            session.steer(ChatPrompt("Change direction", emptyList())).assertSuccess()
            assertEquals(1, fixture.commands.count { it == "steer" })

            val stopping = backgroundScope.async { session.stop() }
            runCurrent()
            assertTrue((session.state.value.chat as? ChatState.Responding)?.stopping == true)
            assertEquals(1, fixture.commands.count { it == "abort" })
            stopping.cancelAndJoin()
        } finally {
            scheduled.cancelAndJoin()
            runCurrent()
            assertFalse((session.state.value.chat as? ChatState.Responding)?.stopping == true)
            assertEquals(0, session.state.value.scheduled)
            session.retire().assertSuccess()
        }
    }

    @Test
    fun deletionRejectsWorkAndRecoveryCannotReopenARetiredSession() = runTest {
        val fixture = ProjectSessionTestFixture(testScheduler)
        val session = fixture.session
        session.markDeleting()
        session.open().assertFailure()
        session.steer(ChatPrompt("Cannot steer", emptyList())).assertFailure()
        session.send(ChatPrompt("Cannot send", emptyList())).assertFailure()
        session.runScheduledTurn("Cannot schedule").assertFailure()

        session.restore()
        session.open().assertSuccess()
        session.retire().assertSuccess()
        session.restore()

        assertEquals(SessionAvailability.Retired, session.state.value.availability)
        session.open().assertFailure()
        session.send(ChatPrompt("Cannot send", emptyList())).assertFailure()
        session.loadOlder().assertFailure()
        session.runScheduledTurn("Cannot schedule").assertFailure()
    }

    @Test
    fun activeViewerPreventsIdleUnloadUntilInactiveForTenMinutes() = runTest {
        val fixture = ProjectSessionTestFixture(testScheduler)
        val session = fixture.session
        try {
            session.setActiveViewer(true)
            session.open().assertSuccess()
            runCurrent()
            assertTrue(session.state.value.loaded)
            assertTrue(session.state.value.hasConfirmedEmptyHistory)

            advanceTimeBy(900_000L)
            runCurrent()
            assertTrue(session.state.value.loaded)
            assertTrue(session.state.value.hasConfirmedEmptyHistory)

            session.setActiveViewer(false)
            advanceTimeBy(599_000L)
            runCurrent()
            assertTrue(session.state.value.loaded)

            session.setActiveViewer(true)
            advanceTimeBy(600_000L)
            runCurrent()
            assertTrue(session.state.value.loaded)

            session.setActiveViewer(false)
            advanceTimeBy(600_000L)
            runCurrent()
            assertFalse(session.state.value.loaded)
        } finally {
            session.retire().assertSuccess()
        }
    }

    @Test
    fun retiringReportsWorkerCloseFailureWithoutWaitingForUnloadedState() = runTest {
        val fixture = ProjectSessionTestFixture(testScheduler, Result.Failure("Could not close worker"))
        fixture.session.open().assertSuccess()
        runCurrent()

        assertEquals("Could not close worker", withTimeout(1_000) { fixture.session.retire() }.assertFailure())
        assertEquals(SessionAvailability.Retired, fixture.session.state.value.availability)
    }
}
