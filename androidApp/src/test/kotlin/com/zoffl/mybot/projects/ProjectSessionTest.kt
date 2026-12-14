package com.zoffl.mybot.projects

import android.app.Application
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.encodeSessionFrames
import com.zoffl.mybot.util.appJson
import kotlinx.serialization.json.decodeFromJsonElement
import com.zoffl.mybot.gateway.runtime.AgentSessionId
import com.zoffl.mybot.gateway.runtime.SessionCommand
import com.zoffl.mybot.gateway.runtime.SessionContent
import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.SessionMessage
import com.zoffl.mybot.gateway.runtime.SessionResponseData
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.service.schedule.ScheduledPromptRunner
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatContent
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.chat.text
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.SessionAvailability
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ProjectSessionTest {
    @Test
    fun historyIsEmptyOnlyAfterTheWorkerConfirmsThereAreNoMessagesOrOlderPages() = runTest {
        val fixture = Fixture(testScheduler, finishStartupAutomatically = false)
        val session = fixture.session
        try {
            assertFalse(session.state.value.hasConfirmedEmptyHistory)
            session.open().assertSuccess()
            runCurrent()
            assertFalse(session.state.value.hasConfirmedEmptyHistory)

            fixture.ready(fixture.idle.copy(historyCursor = "older", hasOlderMessages = true))
            runCurrent()
            assertFalse(session.state.value.hasConfirmedEmptyHistory)
            val recent = SessionMessage("assistant", listOf(SessionContent("text", text = "Recent")), id = "recent")
            fixture.ready(fixture.idle.copy(messages = listOf(recent)))
            runCurrent()
            assertFalse(session.state.value.hasConfirmedEmptyHistory)

            session.control(ChatControl.Clear).assertSuccess()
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
        val fixture = Fixture(testScheduler)
        val session = fixture.session
        val question = ChatPrompt("Question", emptyList())
        try {
            assertTrue(session.reserveBackup())
            try {
                session.open().assertFailure()
                session.send(question).assertFailure()
                session.steer(question).assertFailure()
                session.loadOlder().assertFailure()
                session.control(ChatControl.Clear).assertFailure()
                fixture.runner.run(session, "queued", question.text).assertFailure()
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
            val sent = SessionMessage("user", listOf(SessionContent("text", text = question.text)), id = "sent")
            val answer = SessionMessage("assistant", listOf(SessionContent("text", text = "Answer")), id = "answer")
            fixture.ready(fixture.idle.copy(messages = listOf(sent, answer)))
            runCurrent()
            assertTrue(session.reserveBackup())
            session.releaseBackup()
        } finally {
            session.retire().assertSuccess()
        }
    }

    @Test
    fun aPendingClearBlocksCompetingWorkAndReleasesAdmissionAfterItsReply() = runTest {
        val fixture = Fixture(testScheduler).apply { holdClearReply = true }
        val session = fixture.session
        val clearing = backgroundScope.async { session.control(ChatControl.Clear) }
        try {
            runCurrent()
            val prompt = ChatPrompt("After clear", emptyList())
            session.send(prompt).assertFailure()
            session.steer(prompt).assertFailure()
            session.loadOlder().assertFailure()
            session.control(ChatControl.Stop).assertFailure()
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
        val fixture = Fixture(testScheduler, finishStartupAutomatically = false)
        val session = fixture.session
        val loading = backgroundScope.async { session.loadOlder() }
        try {
            runCurrent()
            assertFalse(session.reserveBackup())
            val recent = SessionMessage("assistant", listOf(SessionContent("text", text = "Recent")), id = "recent")
            fixture.failedCommand = "load_history"
            fixture.ready(fixture.idle.copy(messages = listOf(recent), historyCursor = recent.id, hasOlderMessages = true))
            loading.await().assertFailure()
            runCurrent()
            assertFalse(session.state.value.chat.loadingHistory)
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
        val fixture = Fixture(testScheduler)
        val session = fixture.session
        val scheduled = backgroundScope.async { fixture.runner.run(session, "scheduled", "Question") }
        try {
            runCurrent()
            assertFalse(session.reserveBackup())
            assertFalse(scheduled.isCompleted)
            session.suspendAdmission()
            scheduled.join()
            runCurrent()
            assertTrue(scheduled.isCancelled)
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
        val fixture = Fixture(testScheduler)
        val session = fixture.session
        val run = backgroundScope.async { fixture.runner.run(session, "scheduled", "Question") }
        try {
            runCurrent()
            assertFalse(run.isCompleted)
            val failure = "The worker stopped during the turn"
            fixture.fail(failure)
            assertEquals(failure, run.await().assertFailure())
            assertEquals(failure, fixture.runner.run(session, "scheduled", "Must not replay").assertFailure())
            assertEquals(1, fixture.commands.count { it == "prompt" })
        } finally {
            run.cancelAndJoin()
            session.retire().assertSuccess()
        }
    }

    @Test
    fun scheduledWorkAllowsSteerAndStopButRejectsConcurrentSendAndClear() = runTest {
        val fixture = Fixture(testScheduler)
        val session = fixture.session
        val scheduled = backgroundScope.async { fixture.runner.run(session, "job", "Scheduled question") }
        try {
            runCurrent()
            assertEquals(1, session.state.value.scheduled)
            assertEquals("The conversation has queued work.", session.send(ChatPrompt("Another question", emptyList())).assertFailure())
            assertEquals("The conversation has queued work.", session.control(ChatControl.Clear).assertFailure())
            session.steer(ChatPrompt("Change direction", emptyList())).assertSuccess()
            assertEquals(1, fixture.commands.count { it == "steer" })

            val stopping = backgroundScope.async { session.control(ChatControl.Stop) }
            runCurrent()
            assertEquals(ChatControl.Stop, session.state.value.chat.pendingControl)
            assertEquals(1, fixture.commands.count { it == "abort" })
            stopping.cancelAndJoin()
        } finally {
            scheduled.cancelAndJoin()
            runCurrent()
            assertNull(session.state.value.chat.pendingControl)
            assertEquals(0, session.state.value.scheduled)
            session.retire().assertSuccess()
        }
    }

    @Test
    fun deletionRejectsWorkAndRecoveryCannotReopenARetiredSession() = runTest {
        val fixture = Fixture(testScheduler)
        val session = fixture.session
        session.markDeleting()
        session.open().assertFailure()
        session.steer(ChatPrompt("Cannot steer", emptyList())).assertFailure()
        session.send(ChatPrompt("Cannot send", emptyList())).assertFailure()
        fixture.runner.run(session, "deleting", "Cannot schedule").assertFailure()

        session.restore()
        session.open().assertSuccess()
        session.retire().assertSuccess()
        session.restore()

        assertEquals(SessionAvailability.Retired, session.state.value.availability)
        session.open().assertFailure()
        session.send(ChatPrompt("Cannot send", emptyList())).assertFailure()
        session.loadOlder().assertFailure()
        fixture.runner.run(session, "retired", "Cannot schedule").assertFailure()
    }

    @Test
    fun retiringReportsWorkerCloseFailureWithoutWaitingForUnloadedState() = runTest {
        val fixture = Fixture(testScheduler, Result.Failure("Could not close worker"))
        fixture.session.open().assertSuccess()
        runCurrent()

        assertEquals("Could not close worker", withTimeout(1_000) { fixture.session.retire() }.assertFailure())
        assertEquals(SessionAvailability.Retired, fixture.session.state.value.availability)
    }

    @Test
    fun startupQueuesOneImagePromptAndSendsItWhenHistoryIsReady() = runTest {
        val fixture = Fixture(testScheduler, finishStartupAutomatically = false, cwd = "/projects/notes/chats")
        val session = fixture.session
        val image = ChatImage("photo.png", "image/png")
        try {
            assertEquals("Enter a message or attach an image.", session.send(ChatPrompt("", emptyList())).assertFailure())
            session.send(ChatPrompt("", listOf(image))).assertSuccess()
            assertTrue(session.state.value.pending)
            assertEquals(listOf(ChatContent.Image(image)), session.state.value.chat.messages.single().content)
            assertEquals("The conversation has queued work.", session.send(ChatPrompt("Another prompt", emptyList())).assertFailure())
            assertFalse("prompt" in fixture.commands)

            runCurrent()
            fixture.ready()
            runCurrent()
            assertFalse(session.state.value.pending)
            assertEquals(listOf(image.path), fixture.requests.single { it.type == "prompt" }.images.map { it.path })
            assertEquals(listOf(ChatContent.Image(image)), session.state.value.chat.messages.single().content)
        } finally {
            session.retire().assertSuccess()
        }
    }

    @Test
    fun startupFailureRestoresTheQueuedDraft() = runTest {
        val fixture = Fixture(testScheduler, finishStartupAutomatically = false)
        val session = fixture.session
        val draft = ChatPrompt("Unsent after startup", emptyList())
        try {
            session.send(draft).assertSuccess()
            runCurrent()
            fixture.fail("Startup failed")
            runCurrent()
            assertEquals(ChatPhase.Failed, session.state.value.chat.phase)
            assertEquals("Startup failed", session.state.value.chat.error)
            assertEquals(draft, session.state.value.chat.rejectedPrompt)
            assertTrue(session.state.value.chat.messages.isEmpty())
            assertFalse(session.state.value.pending)
        } finally {
            session.retire().assertSuccess()
        }
    }

    @Test
    fun aQueuedPromptThatCannotReachTheWorkerReturnsToTheDraft() = runTest {
        val fixture = Fixture(testScheduler, finishStartupAutomatically = false)
        fixture.failedCommand = "prompt"
        val session = fixture.session
        val draft = ChatPrompt("Unsent after write error", emptyList())
        try {
            session.send(draft).assertSuccess()
            runCurrent()
            fixture.ready()
            runCurrent()
            assertEquals("Could not send prompt", session.state.value.chat.error)
            assertEquals(draft, session.state.value.chat.rejectedPrompt)
            assertFalse(session.state.value.pending)
        } finally {
            session.retire().assertSuccess()
        }
    }

    @Test
    fun unloadingBeforeStartupRestoresTheDraftAndRemovesItsPendingMessage() = runTest {
        val fixture = Fixture(testScheduler, finishStartupAutomatically = false)
        val session = fixture.session
        val draft = ChatPrompt("Keep this draft", emptyList())
        try {
            session.send(draft).assertSuccess()
            session.unload().assertSuccess()
            runCurrent()
            assertEquals(draft, session.state.value.chat.rejectedPrompt)
            assertTrue(session.state.value.chat.messages.isEmpty())
            assertFalse(session.state.value.loaded)
            assertFalse(session.state.value.pending)
        } finally {
            session.retire().assertSuccess()
        }
    }

    @Test
    fun historyRequestsWaitForStartupAndClearRemovesHistory() = runTest {
        val fixture = Fixture(testScheduler, finishStartupAutomatically = false)
        val session = fixture.session
        try {
            session.steer(ChatPrompt("Not running", emptyList())).assertFailure()
            session.control(ChatControl.Stop).assertFailure()
            val loading = backgroundScope.async { session.loadOlder() }
            runCurrent()
            assertTrue(session.state.value.chat.loadingHistory)
            assertFalse("load_history" in fixture.commands)

            val recent = SessionMessage("assistant", listOf(SessionContent("text", text = "Recent")), id = "recent")
            val older = SessionMessage("assistant", listOf(SessionContent("text", text = "Older")), id = "older")
            fixture.ready(fixture.idle.copy(messages = listOf(recent), historyCursor = recent.id, hasOlderMessages = true))
            loading.await().assertSuccess()
            assertEquals("recent", fixture.requests.single { it.type == "load_history" }.before)
            fixture.ready(fixture.idle.copy(messages = listOf(older, recent)))
            fixture.reply("load_history")
            runCurrent()
            assertEquals(listOf("Older", "Recent"), session.state.value.chat.messages.map { it.text })
            assertFalse(session.state.value.chat.loadingHistory)

            session.control(ChatControl.Clear).assertSuccess()
            assertTrue(session.state.value.chat.messages.isEmpty())
        } finally {
            session.retire().assertSuccess()
        }
    }

    @Test
    fun anUnansweredClearDoesNotBlockRevokingTheSession() = runTest {
        val fixture = Fixture(testScheduler)
        val session = fixture.session
        fixture.holdClearReply = true
        val clearing = backgroundScope.async { session.control(ChatControl.Clear) }
        try {
            runCurrent()
            assertTrue("clear" in fixture.commands)
            assertFalse(clearing.isCompleted)

            val revoking = backgroundScope.async { session.markDeleting() }
            runCurrent()
            assertTrue(revoking.isCompleted)
            assertEquals(SessionAvailability.Deleting, session.state.value.availability)
            session.unload().assertSuccess()
            clearing.await().assertFailure()
        } finally {
            if (!clearing.isCompleted && "clear" in fixture.commands) {
                fixture.ready()
                fixture.reply("clear")
            }
            session.retire().assertSuccess()
        }
    }

    @Test
    fun scheduledWorkUsesVirtualDisplayAndReusesItsCompletedResult() = runTest {
        val fixture = Fixture(testScheduler, origin = ConversationOrigin.OpenChat)
        val session = fixture.session
        try {
            session.open().assertSuccess()
            runCurrent()
            val scheduled = backgroundScope.async { fixture.runner.run(session, "job", "Scheduled") }
            runCurrent()
            assertEquals(listOf(DisplayPolicy.PhysicalAllowed, DisplayPolicy.VirtualOnly), fixture.policies)
            assertEquals("The scheduled turn is already running.", fixture.runner.run(session, "job", "Duplicate").assertFailure())
            assertEquals("A scheduled turn is running.", session.loadOlder().assertFailure())

            val question = SessionMessage("user", listOf(SessionContent("text", text = "Scheduled")), id = "prompt")
            val answer = SessionMessage("assistant", listOf(SessionContent("text", text = "Result")), id = "answer")
            fixture.event(SessionEvent(type = "snapshot", data = fixture.idle.copy(messages = listOf(question, answer))))
            assertEquals("Result", scheduled.await().assertSuccess())
            assertEquals("Result", fixture.runner.run(session, "job", "Never replay").assertSuccess())
            assertEquals(1, fixture.commands.count { it == "prompt" })
            assertFalse(session.state.value.loaded)
        } finally {
            session.retire().assertSuccess()
        }
    }

    @Test
    fun anIdleConversationReleasesItsWorkerAndCanReceiveAnotherPrompt() = runTest {
        val fixture = Fixture(testScheduler)
        val session = fixture.session
        try {
            session.open().assertSuccess()
            runCurrent()
            advanceTimeBy(600_000)
            runCurrent()
            assertFalse(session.state.value.loaded)
            session.send(ChatPrompt("Open again", emptyList())).assertSuccess()
            runCurrent()
            assertEquals(2, fixture.policies.size)
            assertEquals("Open again", fixture.requests.single { it.type == "prompt" }.message)
        } finally {
            session.retire().assertSuccess()
        }
    }

    @Test
    fun botInstructionsLoadOnConfirmedEmptyHistoryAndClearWhenMessagesArrive() = runTest {
        val store = mockk<ProjectStore> {
            coEvery { readInstructions(any()) } returnsMany listOf(Result.Success("# Bot instructions"), Result.Success("  "))
        }
        val fixture = Fixture(testScheduler, finishStartupAutomatically = false, origin = ConversationOrigin.Bot, cwd = "/projects/first", store = store)
        try {
            fixture.session.open().assertSuccess()
            runCurrent()
            assertNull(fixture.session.state.value.botInstructions)
            coVerify(exactly = 0) { store.readInstructions(any()) }

            fixture.ready()
            runCurrent()
            assertEquals("# Bot instructions", fixture.session.state.value.botInstructions)
            coVerify(exactly = 1) { store.readInstructions(any()) }

            fixture.ready(fixture.idle.copy(modelName = "Changed model"))
            runCurrent()
            assertEquals("# Bot instructions", fixture.session.state.value.botInstructions)
            coVerify(exactly = 1) { store.readInstructions(any()) }

            fixture.ready(fixture.idle.copy(messages = listOf(SessionMessage("assistant", listOf(SessionContent("text", "Reply"))))))
            runCurrent()
            assertNull(fixture.session.state.value.botInstructions)

            fixture.ready(fixture.idle.copy(historyCursor = "rev-1"))
            runCurrent()
            assertNull(fixture.session.state.value.botInstructions)
            coVerify(exactly = 2) { store.readInstructions(any()) }
        } finally {
            fixture.session.retire().assertSuccess()
            runCurrent()
        }
    }

    @Test
    fun replacesAnInstructionsReadWhenTheSameBotHasNewlyEmptyHistory() = runTest {
        val firstRead = CompletableDeferred<Result<String?, String>>()
        val secondRead = CompletableDeferred<Result<String?, String>>()
        var nextRead = firstRead
        val store = mockk<ProjectStore> {
            coEvery { readInstructions(any()) } coAnswers {
                val read = nextRead
                nextRead = secondRead
                withContext(NonCancellable) { read.await() }
            }
        }
        val fixture = Fixture(testScheduler, finishStartupAutomatically = false, origin = ConversationOrigin.Bot, cwd = "/projects/first", store = store)
        try {
            fixture.session.open().assertSuccess()
            fixture.ready()
            runCurrent()

            fixture.ready(fixture.idle.copy(historyCursor = "rev-2"))
            runCurrent()
            firstRead.complete(Result.Success("Old instructions"))
            runCurrent()

            assertNull(fixture.session.state.value.botInstructions)
            coVerify(exactly = 2) { store.readInstructions(any()) }
            secondRead.complete(Result.Failure("Could not read instructions"))
            runCurrent()
            assertNull(fixture.session.state.value.botInstructions)
        } finally {
            firstRead.complete(Result.Success(null))
            secondRead.complete(Result.Success(null))
            fixture.session.retire().assertSuccess()
            runCurrent()
        }
    }

    private class Fixture(
        scheduler: TestCoroutineScheduler,
        closeResult: Result<Unit, String> = Result.Success(Unit),
        private val finishStartupAutomatically: Boolean = true,
        origin: ConversationOrigin = ConversationOrigin.Scheduled,
        cwd: String = "/workspace",
        store: ProjectStore = mockk { coEvery { readInstructions(any()) } returns Result.Success(null) },
    ) {
        val requests = mutableListOf<SessionCommand>()
        val commands get() = requests.map { it.type }
        val policies = mutableListOf<DisplayPolicy>()
        val idle = SessionResponseData(thinkingLevel = "off", activity = "idle", activityMessage = "")
        var failedCommand: String? = null
        var holdClearReply = false
        var onCommandDispatched: (String) -> Unit = {}
        private val dispatcher = StandardTestDispatcher(scheduler)
        private val workers = linkedMapOf<AgentSessionId, Channel<Result<SessionEvent, String>>>()
        private val owners = mutableMapOf<AgentSessionId, String>()
        private val device = DeviceTestOwners(dispatcher).deviceControl
        private val host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any(), any()) } coAnswers {
                policies.add(arg(3))
                val worker = AgentSessionId("worker-${workers.size}")
                workers[worker] = Channel(Channel.UNLIMITED)
                owners[worker] = thirdArg()
                if (finishStartupAutomatically) event(SessionEvent(type = "snapshot", data = idle), worker)
                Result.Success(worker)
            }
            every { events(any()) } answers { workers.getValue(firstArg()).receiveAsFlow().encodeSessionFrames() }
            every { send(any(), any()) } answers {
                val command = appJson.decodeFromJsonElement<SessionCommand>(secondArg())
                requests.add(command)
                if (command.type == failedCommand) return@answers Result.Failure("Could not send ${command.type}")
                val worker = firstArg<AgentSessionId>()
                when (command.type) {
                    "clear" -> if (!holdClearReply) {
                        event(SessionEvent(type = "snapshot", data = idle), worker)
                        respond(worker, command)
                    }
                    "prompt", "steer" -> respond(worker, command, SessionResponseData(disposition = "accepted"))
                }
                if (command.type == "prompt") {
                    event(SessionEvent(type = "snapshot", data = idle.copy(isBusy = true, activity = "working")), worker)
                }
                onCommandDispatched(command.type)
                Result.Success(Unit)
            }
            every { close(any()) } answers { workers.getValue(firstArg()).close(); Unit }
            coEvery { awaitClosed(any()) } coAnswers {
                owners.remove(firstArg<AgentSessionId>())
                closeResult
            }
        }
        val session = ProjectSession(host, device, store, dispatcher, SessionLocation("session", cwd, origin))
        val runner = ScheduledPromptRunner(mockk(), mockk(), mockk())

        fun ready(data: SessionResponseData = idle) = event(SessionEvent(type = "snapshot", data = data))

        fun reply(type: String) = respond(workers.keys.last(), requests.last { it.type == type })

        private fun respond(worker: AgentSessionId, command: SessionCommand, data: SessionResponseData? = null) =
            event(SessionEvent(id = command.id, type = "response", command = command.type, success = true, data = data), worker)

        fun fail(message: String) {
            check(workers.values.last().trySend(Result.Failure(message)).isSuccess)
        }

        fun event(frame: SessionEvent, worker: AgentSessionId = workers.keys.last()) {
            check(workers.getValue(worker).trySend(Result.Success(frame)).isSuccess)
        }
    }
}
