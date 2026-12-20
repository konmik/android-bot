package com.zoffl.mybot.projects

import com.zoffl.mybot.fixtures.mockDispatchers
import android.app.Application
import android.content.Context
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.ChatContent
import com.zoffl.mybot.gateway.runtime.ChatPrompt
import com.zoffl.mybot.gateway.runtime.HostCommand
import com.zoffl.mybot.gateway.runtime.HostSessionKey
import com.zoffl.mybot.gateway.runtime.hostEventEnvelope
import com.zoffl.mybot.gateway.runtime.toJsonObject
import com.zoffl.mybot.gateway.runtime.LinuxProcessId
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.gateway.runtime.chatMessageText
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.chat.chatPhaseOf
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.SessionAvailability
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.appJson
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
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
import com.zoffl.mybot.stateful.chat.data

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
        val fixture = Fixture(testScheduler, finishStartupAutomatically = false)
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
        val fixture = Fixture(testScheduler).apply { holdClearReply = true }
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
        val fixture = Fixture(testScheduler, finishStartupAutomatically = false)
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
        val fixture = Fixture(testScheduler)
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
        val fixture = Fixture(testScheduler)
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
        val fixture = Fixture(testScheduler)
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
        val fixture = Fixture(testScheduler)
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
            assertEquals(listOf(ChatContent.Image(image)), session.state.value.chat.data.messages.single().content)
            assertEquals("The conversation has queued work.", session.send(ChatPrompt("Another prompt", emptyList())).assertFailure())
            assertFalse("prompt" in fixture.commands)

            runCurrent()
            fixture.ready()
            runCurrent()
            assertFalse(session.state.value.pending)
            assertEquals(listOf(image.path), fixture.requests.single { it.getValue("type").jsonPrimitive.content == "prompt" }["images"]!!.jsonArray.map { it.jsonObject.getValue("path").jsonPrimitive.content })
            assertEquals(listOf(ChatContent.Image(image)), session.state.value.chat.data.messages.single().content)
        } finally {
            session.retire().assertSuccess()
        }
    }

    @Test
    fun startupFailureRestoresTheQueuedDraft() = runTest {
        val fixture = Fixture(testScheduler, finishStartupAutomatically = false)
        val session = fixture.session
        val draft = ChatPrompt("Unsent after startup", emptyList())
        val rejected = mutableListOf<ChatPrompt>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { session.rejectedPrompts.collect(rejected::add) }
        try {
            session.send(draft).assertSuccess()
            runCurrent()
            fixture.fail("Startup failed")
            runCurrent()
            assertEquals(ChatPhase.Failed, chatPhaseOf(session.state.value.chat))
            assertEquals("Startup failed", session.state.value.chat.data.error)
            assertEquals(draft, rejected.lastOrNull())
            assertTrue(session.state.value.chat.data.messages.isEmpty())
            assertFalse(session.state.value.pending)
        } finally {
            collector.cancel()
            session.retire().assertSuccess()
        }
    }

    @Test
    fun aQueuedPromptThatCannotReachTheWorkerReturnsToTheDraft() = runTest {
        val fixture = Fixture(testScheduler, finishStartupAutomatically = false)
        fixture.failedCommand = "prompt"
        val session = fixture.session
        val draft = ChatPrompt("Unsent after write error", emptyList())
        val rejected = mutableListOf<ChatPrompt>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { session.rejectedPrompts.collect(rejected::add) }
        try {
            session.send(draft).assertSuccess()
            runCurrent()
            fixture.ready()
            runCurrent()
            assertEquals("Could not send prompt", session.state.value.chat.data.error)
            assertEquals(draft, rejected.lastOrNull())
            assertFalse(session.state.value.pending)
        } finally {
            collector.cancel()
            session.retire().assertSuccess()
        }
    }

    @Test
    fun unloadingBeforeStartupRestoresTheDraftAndRemovesItsPendingMessage() = runTest {
        val fixture = Fixture(testScheduler, finishStartupAutomatically = false)
        val session = fixture.session
        val draft = ChatPrompt("Keep this draft", emptyList())
        val rejected = mutableListOf<ChatPrompt>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { session.rejectedPrompts.collect(rejected::add) }
        try {
            session.send(draft).assertSuccess()
            session.unload().assertSuccess()
            runCurrent()
            assertEquals(draft, rejected.lastOrNull())
            assertTrue(session.state.value.chat.data.messages.isEmpty())
            assertFalse(session.state.value.loaded)
            assertFalse(session.state.value.pending)
        } finally {
            collector.cancel()
            session.retire().assertSuccess()
        }
    }

    @Test
    fun historyRequestsWaitForStartupAndClearRemovesHistory() = runTest {
        val fixture = Fixture(testScheduler, finishStartupAutomatically = false)
        val session = fixture.session
        try {
            session.steer(ChatPrompt("Not running", emptyList())).assertFailure()
            session.stop().assertFailure()
            val loading = backgroundScope.async { session.loadOlder() }
            runCurrent()
            assertTrue(session.state.value.chat.data.loadingHistory)
            assertFalse("load_history" in fixture.commands)

            val recent = fixture.textMessage("assistant", "Recent", "recent")
            val older = fixture.textMessage("assistant", "Older", "older")
            fixture.ready(fixture.snapshot(messages = listOf(recent), historyCursor = "recent", hasOlderMessages = true))
            loading.await().assertSuccess()
            assertEquals("recent", fixture.requests.single { it.getValue("type").jsonPrimitive.content == "load_history" }.getValue("before").jsonPrimitive.content)
            fixture.ready(fixture.snapshot(messages = listOf(older, recent)))
            fixture.reply("load_history")
            runCurrent()
            assertEquals(listOf("Older", "Recent"), session.state.value.chat.data.messages.map(::chatMessageText))
            assertFalse(session.state.value.chat.data.loadingHistory)

            session.clear().assertSuccess()
            assertTrue(session.state.value.chat.data.messages.isEmpty())
        } finally {
            session.retire().assertSuccess()
        }
    }

    @Test
    fun anUnansweredClearDoesNotBlockRevokingTheSession() = runTest {
        val fixture = Fixture(testScheduler)
        val session = fixture.session
        fixture.holdClearReply = true
        val clearing = backgroundScope.async { session.clear() }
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
            val scheduled = backgroundScope.async { session.runScheduledTurn("Scheduled") }
            runCurrent()
            assertEquals(listOf(DisplayPolicy.PhysicalAllowed, DisplayPolicy.VirtualOnly), fixture.policies)
            assertEquals("A scheduled turn is running.", session.loadOlder().assertFailure())

            val question = fixture.textMessage("user", "Scheduled", "prompt")
            val answer = fixture.textMessage("assistant", "Result", "answer")
            fixture.event(fixture.snapshot(messages = listOf(question, answer)))
            assertEquals("Result", scheduled.await().assertSuccess())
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
            assertEquals("Open again", fixture.requests.single { it.getValue("type").jsonPrimitive.content == "prompt" }.getValue("message").jsonPrimitive.content)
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

            fixture.ready(fixture.snapshot(modelName = "Changed model"))
            runCurrent()
            assertEquals("# Bot instructions", fixture.session.state.value.botInstructions)
            coVerify(exactly = 1) { store.readInstructions(any()) }

            fixture.ready(fixture.snapshot(messages = listOf(fixture.textMessage("assistant", "Reply"))))
            runCurrent()
            assertNull(fixture.session.state.value.botInstructions)

            fixture.ready(fixture.snapshot(historyCursor = "rev-1"))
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

            fixture.ready(fixture.snapshot(historyCursor = "rev-2"))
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
        val requests = mutableListOf<JsonObject>()
        val commands get() = requests.map { it.getValue("type").jsonPrimitive.content }
        val policies = mutableListOf<DisplayPolicy>()
        var failedCommand: String? = null
        var holdClearReply = false
        var onCommandDispatched: (String) -> Unit = {}
        private val dispatcher = StandardTestDispatcher(scheduler)
        private val workers = linkedMapOf<HostSessionKey, Channel<Result<JsonObject, String>>>()
        private val owners = mutableMapOf<HostSessionKey, String>()
        private val device = DeviceTestOwners(dispatcher).deviceControl
        private var nextKey = 0L
        private val host = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                policies.add(arg(3))
                val worker = HostSessionKey(++nextKey)
                workers[worker] = Channel(Channel.UNLIMITED)
                owners[worker] = thirdArg()
                if (finishStartupAutomatically) event(snapshot(), worker)
                Result.Success(worker)
            }
            every { events(any()) } answers { workers.getValue(firstArg()).receiveAsFlow().map { it.map(::hostEventEnvelope) } }
            every { send(any(), any()) } answers {
                val command = secondArg<HostCommand<*>>().toJsonObject()
                val type = command.getValue("type").jsonPrimitive.content
                requests.add(command)
                if (type == failedCommand) return@answers Result.Failure("Could not send $type")
                val worker = firstArg<HostSessionKey>()
                when (type) {
                    "clear" -> if (!holdClearReply) {
                        event(snapshot(), worker)
                        respond(worker, command)
                    }
                    "prompt", "steer" -> respond(worker, command)
                }
                if (type == "prompt") {
                    event(snapshot(isBusy = true, activity = "working"), worker)
                }
                onCommandDispatched(type)
                Result.Success(Unit)
            }
            every { closeSession(any()) } answers { workers.getValue(firstArg()).close(); Unit }
            coEvery { awaitClosed(any()) } coAnswers {
                owners.remove(firstArg<HostSessionKey>())
                closeResult
            }
        }
        val session = ProjectSession(host, device, store, mockDispatchers(dispatcher), SessionLocation("session", cwd, origin))

        fun textMessage(role: String, text: String, id: String? = null) = buildJsonObject {
            put("role", role)
            if (id != null) put("id", id)
            putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", text) }) }
        }

        fun snapshot(
            messages: List<JsonObject> = emptyList(),
            historyCursor: String? = null,
            hasOlderMessages: Boolean = false,
            isBusy: Boolean = false,
            activity: String = "idle",
            modelName: String? = null,
        ) = buildJsonObject {
            put("type", "snapshot")
            putJsonObject("data") {
                put("messages", JsonArray(messages))
                if (historyCursor == null) put("historyCursor", JsonNull) else put("historyCursor", historyCursor)
                put("hasOlderMessages", hasOlderMessages)
                put("isStreaming", false)
                put("isBusy", isBusy)
                put("thinkingLevel", "off")
                put("activity", activity)
                put("activityMessage", "")
                if (modelName != null) put("modelName", modelName)
            }
        }

        fun ready(frame: JsonObject = snapshot()) = event(frame)

        fun reply(type: String) = respond(workers.keys.last(), requests.last { it.getValue("type").jsonPrimitive.content == type })

        private fun respond(worker: HostSessionKey, command: JsonObject) = event(buildJsonObject {
            put("id", command.getValue("id").jsonPrimitive.content)
            put("type", "response")
            put("command", command.getValue("type").jsonPrimitive.content)
            put("success", true)
        }, worker)

        fun fail(message: String) {
            check(workers.values.last().trySend(Result.Failure(message)).isSuccess)
        }

        fun event(frame: JsonObject, worker: HostSessionKey = workers.keys.last()) {
            check(workers.getValue(worker).trySend(Result.Success(frame)).isSuccess)
        }
    }
}
