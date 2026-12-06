package com.zoffl.mybot.app.gateway.pi

import android.app.Application
import android.app.ForegroundServiceStartNotAllowedException
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.appJson
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PiGatewayTest {
    @Test
    fun unobservedSessionsDoNotOpenAndIgnoreStrayUpdates() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        pipe.connectAndReady()
        assertNull(pipe.tryTakeCommand())

        pipe.session("/projects/other/chat", "stray", isBusy = true, prompt = WirePrompt.Running("p1"))
        pipe.streamingMessage("/projects/other/chat", "stray", text("assistant", "ignored"))
        pipe.flush()

        val observer = observe(pipe, directory)
        pipe.flush()
        val request = pipe.takeGetState(directory)
        assertTrue(observer.events.isEmpty())

        pipe.sessionReply(request, "fresh")
        pipe.flush()
        assertEquals(listOf(PiSessionEvent.Ready(PiSessionState())), observer.events)
    }

    @Test
    fun cancellingLastObserverClosesInOwnerScopeAndBlocksStaleUpdatesBeforeReopen() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        pipe.connectAndReady()
        val first = observe(pipe, directory)
        pipe.flush()
        pipe.sessionReply(pipe.takeGetState(directory), "s1")
        pipe.flush()
        assertEquals(PiSessionEvent.Ready(PiSessionState()), first.latest)

        first.job.cancelAndJoin()
        pipe.flush()
        val close = pipe.takeCloseSession(directory)

        val second = observe(pipe, directory)
        pipe.flush()
        pipe.session(directory, "stale", messages = listOf(text("assistant", "stale")))
        pipe.flush()
        assertTrue(second.events.isEmpty())
        assertNull(pipe.tryTakeCommand())

        pipe.acknowledge(close)
        pipe.flush()
        val reopen = pipe.takeGetState(directory)
        val freshMessage = text("assistant", "Fresh")
        pipe.sessionReply(reopen, "s2", messages = listOf(freshMessage))
        pipe.flush()
        assertEquals(listOf(PiSessionEvent.Ready(PiSessionState(messages = listOf(freshMessage)))), second.events)
    }

    @Test
    fun overlappingObserversShareOneOpenSessionAndCloseOnlyAfterAllLeave() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        pipe.connectAndReady()
        val first = observe(pipe, directory)
        pipe.flush()
        pipe.sessionReply(pipe.takeGetState(directory), "s1")
        pipe.flush()

        val second = observe(pipe, directory)
        pipe.flush()
        assertNull(pipe.tryTakeCommand())
        assertEquals(PiSessionEvent.Ready(PiSessionState()), first.latest)
        assertEquals(PiSessionEvent.Ready(PiSessionState()), second.latest)

        first.job.cancelAndJoin()
        pipe.flush()
        assertNull(pipe.tryTakeCommand())

        val liveMessage = text("assistant", "Still live")
        pipe.session(directory, "s1", messages = listOf(liveMessage))
        pipe.flush()
        assertEquals(PiSessionEvent.Ready(PiSessionState(messages = listOf(liveMessage))), second.latest)

        second.job.cancelAndJoin()
        pipe.flush()
        pipe.acknowledge(pipe.takeCloseSession(directory))
        pipe.flush()
    }

    @Test
    fun cancellingBeforeReadyDoesNotScheduleClose() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val first = observe(pipe, directory)
        pipe.flush()
        first.job.cancelAndJoin()

        pipe.connectAndReady()
        assertNull(pipe.tryTakeCommand())

        val second = observe(pipe, directory)
        pipe.flush()
        pipe.sessionReply(pipe.takeGetState(directory), "fresh")
        pipe.flush()
        assertEquals(listOf(PiSessionEvent.Ready(PiSessionState())), second.events)
    }

    @Test
    fun startPromptWaitsForInFlightCloseSession() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        pipe.connectAndReady()
        val observer = observe(pipe, directory)
        pipe.flush()
        pipe.sessionReply(pipe.takeGetState(directory), "s1")
        pipe.flush()

        observer.job.cancelAndJoin()
        pipe.flush()
        val close = pipe.takeCloseSession(directory)

        var promptResult: Result<Unit, String>? = null
        val promptJob = launch { promptResult = pipe.gateway.startPrompt(directory, "After close") }
        pipe.flush()
        assertNull(pipe.tryTakeCommand())
        assertFalse(promptJob.isCompleted)

        pipe.acknowledge(close)
        pipe.flush()
        val prompt = pipe.takeCommand()
        assertEquals("prompt", prompt.type)
        assertEquals(directory, prompt.cwd)

        pipe.acknowledge(prompt)
        pipe.flush()
        assertEquals(Result.Success(Unit), promptResult)
    }

    @Test
    fun cancellingWhileGetStateIsInFlightStillSendsCloseSession() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        pipe.connectAndReady()
        val observer = observe(pipe, directory)
        pipe.flush()
        val pendingGetState = pipe.takeGetState(directory)

        observer.job.cancelAndJoin()
        pipe.flush()
        pipe.acknowledge(pipe.takeCloseSession(directory))
        pipe.flush()

        pipe.sessionReply(pendingGetState, "late")
        pipe.flush()

        val next = observe(pipe, directory)
        pipe.flush()
        pipe.sessionReply(pipe.takeGetState(directory), "fresh")
        pipe.flush()
        assertEquals(listOf(PiSessionEvent.Ready(PiSessionState())), next.events)
    }

    @Test
    fun deliversOutOfOrderRepliesAndIgnoresCancelledAndTimedOutReplies() = withPipe { pipe ->
        pipe.connectAndReady()
        val first = observe(pipe, "/projects/a/chat")
        val second = observe(pipe, "/projects/b/chat")
        pipe.flush()
        val requestA = pipe.takeGetState("/projects/a/chat")
        val requestB = pipe.takeGetState("/projects/b/chat")

        pipe.sessionReply(requestB, "b")
        pipe.flush()
        assertEquals(listOf(PiSessionEvent.Ready(PiSessionState())), second.events)
        assertTrue(first.events.isEmpty())

        val history = listOf(text("user", "Earlier prompt"))
        pipe.sessionReply(requestA, "a", messages = history)
        pipe.flush()
        assertEquals(listOf(PiSessionEvent.Ready(PiSessionState(messages = history))), first.events)

        val timedOut = observe(pipe, "/projects/c/chat")
        pipe.flush()
        val timedOutRequest = pipe.takeGetState("/projects/c/chat")
        advanceTimeBy(15_000)
        pipe.flush()
        assertEquals(listOf(PiSessionEvent.OpenFailed("Pi did not reply in time.")), timedOut.events)

        pipe.sessionReply(timedOutRequest, "expired")
        pipe.flush()
        assertEquals(listOf(PiSessionEvent.OpenFailed("Pi did not reply in time.")), timedOut.events)
    }

    @Test
    fun rejectsMalformedMissingAndFailedPayloads() = withPipe { pipe ->
        pipe.connectAndReady()
        val observer = observe(pipe, "/projects/a/chat")
        var prompt: Result<Unit, String>? = null
        val prompting = launch { prompt = pipe.gateway.startPrompt("/projects/b/chat", "B") }
        pipe.flush()
        val sessionCommand = pipe.takeGetState("/projects/a/chat")
        val promptCommand = pipe.takeCommand()

        pipe.malformedReply(sessionCommand)
        pipe.flush()
        assertEquals(listOf(PiSessionEvent.OpenFailed("Invalid Pi RPC reply payload.")), observer.events)
        assertFalse(prompting.isCompleted)

        pipe.acknowledge(promptCommand)
        pipe.flush()
        assertEquals(Result.Success(Unit), prompt)

        val missingObserver = observe(pipe, "/projects/c/chat")
        pipe.flush()
        pipe.replyWithoutPayload(pipe.takeGetState("/projects/c/chat"))
        pipe.flush()
        assertEquals(listOf(PiSessionEvent.OpenFailed("Pi RPC reply did not contain a payload.")), missingObserver.events)

        val failedObserver = observe(pipe, "/projects/d/chat")
        pipe.flush()
        pipe.failedReply(pipe.takeGetState("/projects/d/chat"), "Forbidden.")
        pipe.flush()
        assertEquals(listOf(PiSessionEvent.OpenFailed("Forbidden.")), failedObserver.events)
    }

    @Test
    fun foldsStreamingUpdatesPartialsAllWireRolesAndRetriesCancellation() = withPipe { pipe ->
        pipe.connectAndReady()
        val directory = "/projects/a/chat"
        val observer = observe(pipe, directory)
        pipe.flush()
        val request = pipe.takeGetState(directory)

        pipe.sendRaw("not-json")
        pipe.sendRaw("""{"type":"ready"}""")
        pipe.sendRaw("""{"type":"response","success":true}""")
        pipe.sendRaw(
            """
            {
              "type": "response",
              "id": "${request.id}",
              "success": true,
              "data": {
                "sessionId": "s1",
                "busy": true,
                "prompt": {"type": "running", "id": "p1"},
                "partial": {"role": "assistant", "content": [{"type": "text", "text": "Hel"}]},
                "messages": [
                  {
                    "role": "user",
                    "content": [
                      {"type": "text", "text": "hello"},
                      {"type": "text", "text": "   "},
                      {"type": "text"},
                      {"type": "toolCall", "name": "bash"},
                      {"type": "toolCall"},
                      {"type": "image"},
                      {"type": "unknown"}
                    ],
                    "errorMessage": "   "
                  },
                  {"role": "assistant", "content": [{"type": "text", "text": "reply"}], "errorMessage": "rate limited"},
                  {"role": "system", "content": []},
                  {"role": "toolResult", "toolName": "bash", "content": [{"type": "text", "text": "ok"}]},
                  {"role": "custom", "content": []}
                ]
              }
            }
            """.trimIndent(),
        )
        pipe.flush()

        val initial = (observer.latest as PiSessionEvent.Ready).session
        assertEquals(6, initial.messages.size)
        assertEquals(PiPromptState.Running, initial.prompt)
        assertEquals(PiMessageRole.ToolResult("bash"), initial.messages[3].role)
        assertEquals(PiMessageRole.Other, initial.messages[4].role)

        pipe.streamingMessage(directory, "s1", text("assistant", "Hello there"))
        pipe.streamingMessage(directory, "wrong-session", text("assistant", "ignored"))
        pipe.flush()
        assertEquals(text("assistant", "Hello there"), (observer.latest as PiSessionEvent.Ready).session.messages.last())

        var stopped: Result<Unit, String>? = null
        launch { stopped = pipe.gateway.cancelPrompt(directory) }
        pipe.flush()
        val cancel = pipe.takeCancellation(directory, "p1")
        pipe.session(directory, "s1", isBusy = true, prompt = WirePrompt.Stopping("p1"))
        pipe.acknowledge(cancel)
        pipe.flush()
        assertEquals(Result.Success(Unit), stopped)
        assertEquals(PiPromptState.Stopping, (observer.latest as PiSessionEvent.Ready).session.prompt)

        var retried: Result<Unit, String>? = null
        launch { retried = pipe.gateway.cancelPrompt(directory) }
        pipe.flush()
        val retryCancel = pipe.takeCancellation(directory, "p1")
        assertNotEquals(cancel.id, retryCancel.id)
        pipe.session(directory, "s1", isBusy = false, prompt = WirePrompt.Finished("p1", "Model failed."))
        pipe.acknowledge(retryCancel)
        pipe.flush()
        assertEquals(Result.Success(Unit), retried)
        assertEquals(PiPromptState.Finished("Model failed."), (observer.latest as PiSessionEvent.Ready).session.prompt)

        assertEquals(Result.Success(Unit), pipe.gateway.cancelPrompt(directory))
        assertNull(pipe.tryTakeCommand())
    }

    @Test
    fun liveSessionPushBeforeInitialReplyPreservesLatestAndHostDisconnectPreservesPartial() = withPipe { pipe ->
        pipe.connectAndReady()
        val directory = "/projects/a/chat"
        val observer = observe(pipe, directory)
        pipe.flush()
        val request = pipe.takeGetState(directory)

        val liveMessage = text("assistant", "Latest")
        pipe.session(directory, "live", messages = listOf(liveMessage), isBusy = true, prompt = WirePrompt.Running("p1"))
        pipe.streamingMessage(directory, "live", text("assistant", "partial"))
        pipe.flush()
        assertTrue(observer.events.isEmpty())

        pipe.sessionReply(request, "stale")
        pipe.flush()
        assertEquals(
            listOf(liveMessage, text("assistant", "partial")),
            (observer.latest as PiSessionEvent.Ready).session.messages,
        )

        pipe.sendUnavailable("Host crashed.")
        pipe.flush()
        assertEquals(
            PiSessionEvent.Disconnected(
                error = "Host crashed.",
                session = PiSessionState(messages = listOf(liveMessage, text("assistant", "partial")), isBusy = false, prompt = null),
            ),
            observer.latest,
        )

        val lateObserver = observe(pipe, "/projects/b/chat")
        pipe.flush()
        assertEquals(listOf(PiSessionEvent.Disconnected("Host crashed.", null)), lateObserver.events)
    }

    @Test
    fun disconnectCompletesPendingRequestsAndRejectsLateReplies() = withPipe { pipe ->
        pipe.connectAndReady()
        val directory = "/projects/a/chat"
        val observer = observe(pipe, directory)
        pipe.flush()
        pipe.sessionReply(pipe.takeGetState(directory), "s1")
        pipe.flush()

        var firstResult: Result<Unit, String>? = null
        var secondResult: Result<Unit, String>? = null
        val first = launch { firstResult = pipe.gateway.startPrompt(directory, "First") }
        val second = launch { secondResult = pipe.gateway.startPrompt(directory, "Second") }
        pipe.flush()
        val firstCommand = pipe.takeCommand()
        val secondCommand = pipe.takeCommand()

        pipe.sendUnavailable("Host crashed.")
        pipe.flush()
        assertTrue(first.isCompleted)
        assertTrue(second.isCompleted)
        assertEquals(Result.Failure("Host crashed."), firstResult)
        assertEquals(Result.Failure("Host crashed."), secondResult)
        assertEquals(PiSessionEvent.Disconnected("Host crashed.", PiSessionState()), observer.latest)

        pipe.acknowledge(firstCommand)
        pipe.acknowledge(secondCommand)
        pipe.session(directory, "late", isBusy = true, prompt = WirePrompt.Running("late"))
        pipe.flush()
        assertEquals(PiSessionEvent.Disconnected("Host crashed.", PiSessionState()), observer.latest)
        assertEquals(Result.Failure("Host crashed."), pipe.gateway.startPrompt(directory, "After disconnect"))
        assertNull(pipe.tryTakeCommand())
    }

    @Test
    fun disconnectsWhenIncomingBufferOverflows() = withPipe { pipe ->
        pipe.connectAndReady()
        val observer = observe(pipe, "/projects/a/chat")
        pipe.flush()
        repeat(300) { pipe.sendRaw("""{"type":"ready"}""") }
        shadowOf(Looper.getMainLooper()).idle()
        pipe.flush()
        assertEquals(
            PiSessionEvent.Disconnected("The Pi process output buffer overflowed.", null),
            observer.latest,
        )
    }

    @Test
    fun handlesServiceStartRestrictionsBindFailuresDeadBindersAndBufferOverflow() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = mockk<AppDispatchers> { every { io } returns dispatcher }

        var restrictedConn: ServiceConnection? = null
        val restrictedApp = mockk<Application> {
            every { packageName } returns "com.zoffl.mybot.app"
            every { startForegroundService(any()) } throws ForegroundServiceStartNotAllowedException("bg")
            every { bindService(any(), any(), any<Int>()) } answers { restrictedConn = secondArg(); true }
            every { unbindService(any()) } just runs
        }
        val restricted = createGateway(restrictedApp, dispatchers)
        runCurrent()
        assertNotNull(restrictedConn)
        restrictedConn!!.onServiceDisconnected(ComponentName("com.zoffl.mybot.app", "Pi"))
        runCurrent()
        verify(exactly = 1) { restrictedApp.unbindService(restrictedConn!!) }
        assertEquals(Result.Failure("The Pi process stopped."), restricted.startPrompt("/projects/a", "hi"))

        val blockedApp = mockk<Application> {
            every { packageName } returns "com.zoffl.mybot.app"
            every { startForegroundService(any()) } throws SecurityException("blocked")
            every { bindService(any(), any(), any<Int>()) } returns true
            every { unbindService(any()) } just runs
        }
        val blocked = createGateway(blockedApp, dispatchers)
        val blockedEvents = mutableListOf<PiSessionEvent>()
        val blockedJob = backgroundScope.launch { blocked.observeSession("/projects/a").collect { blockedEvents += it } }
        runCurrent()
        assertEquals(listOf(PiSessionEvent.Disconnected("Could not start the Pi process.", null)), blockedEvents)
        blockedJob.cancelAndJoin()

        val refusedApp = mockApp(onBind = { false })
        val refused = createGateway(refusedApp, dispatchers)
        assertEquals(Result.Failure("Could not connect to the Pi process."), refused.startPrompt("/projects/a", "hi"))

        val deadBinder = mockk<IBinder> {
            every { queryLocalInterface(any()) } returns null
            every { transact(any(), any(), any(), any()) } throws DeadObjectException()
        }
        var deadConn: ServiceConnection? = null
        val deadApp = mockApp(onBind = { deadConn = it; true })
        val dead = createGateway(deadApp, dispatchers)
        runCurrent()
        deadConn!!.onServiceConnected(ComponentName("com.zoffl.mybot.app", "Pi"), deadBinder)
        runCurrent()
        assertEquals(Result.Failure("Could not send message to the Pi process."), dead.startPrompt("/projects/a", "hi"))
        verify(exactly = 1) { deadApp.unbindService(deadConn) }

        var nullConn: ServiceConnection? = null
        val nullApp = mockApp(onBind = { nullConn = it; true })
        val nullClient = createGateway(nullApp, dispatchers)
        runCurrent()
        nullConn!!.onServiceConnected(ComponentName("com.zoffl.mybot.app", "Pi"), null)
        runCurrent()
        assertEquals(Result.Failure("Could not connect to the Pi process."), nullClient.startPrompt("/projects/a", "hi"))

        var dyingConn: ServiceConnection? = null
        val dyingApp = mockApp(onBind = { dyingConn = it; true })
        val dyingClient = createGateway(dyingApp, dispatchers)
        runCurrent()
        dyingConn!!.onBindingDied(ComponentName("com.zoffl.mybot.app", "Pi"))
        runCurrent()
        assertEquals(Result.Failure("The Pi process stopped."), dyingClient.startPrompt("/projects/a", "hi"))

        var writeFailCalls = 0
        val writeFailBinder = mockk<IBinder> {
            every { queryLocalInterface(any()) } returns null
            every { transact(any(), any(), any(), any()) } answers {
                writeFailCalls += 1
                if (writeFailCalls == 1) true else throw DeadObjectException()
            }
        }
        var writeFailConn: ServiceConnection? = null
        val writeFailApp = mockApp(onBind = { writeFailConn = it; true })
        val writeFailGateway = createGateway(writeFailApp, dispatchers)
        runCurrent()
        writeFailConn!!.onServiceConnected(ComponentName("com.zoffl.mybot.app", "Pi"), writeFailBinder)
        runCurrent()
        writeFailConn.onServiceDisconnected(ComponentName("com.zoffl.mybot.app", "Pi"))
        runCurrent()
        assertEquals(Result.Failure("The Pi process stopped."), writeFailGateway.startPrompt("/projects/a", "hi"))
    }

    @Test
    fun aSlowObserverSeesFinalHistoryAndDoesNotBlockAnotherRequest() = withPipe { pipe ->
        pipe.connectAndReady()
        val directory = "/projects/a/chat"
        val observerA = observe(pipe, directory)
        pipe.flush()
        pipe.sessionReply(pipe.takeGetState(directory), "a")
        pipe.flush()

        var result: Result<Unit, String>? = null
        val prompting = launch { result = pipe.gateway.startPrompt(directory, "A") }
        pipe.flush()
        val prompt = pipe.takeCommand()
        val user = text("user", "A")
        val firstChunk = text("assistant", "first")
        pipe.session(directory, "a", messages = listOf(user), isBusy = true, prompt = WirePrompt.Running(prompt.id))
        pipe.acknowledge(prompt)
        pipe.streamingMessage(directory, "a", firstChunk)
        pipe.flush()

        val resumeObserver = MutableStateFlow(false)
        var observed: PiSessionState? = null
        val slowObserver = launch {
            observed = pipe.gateway.observeSession(directory)
                .mapNotNull { (it as? PiSessionEvent.Ready)?.session }
                .onEach { if (it.messages.lastOrNull() == firstChunk) resumeObserver.first { ready -> ready } }
                .first { !it.isBusy }
        }
        pipe.flush()

        val laterChunk = text("assistant", "A replacement snapshot")
        pipe.streamingMessage(directory, "a", laterChunk)
        val observerB = observe(pipe, "/projects/b/chat")
        pipe.flush()
        pipe.sessionReply(pipe.takeGetState("/projects/b/chat"), "b")
        pipe.flush()
        assertEquals(PiSessionEvent.Ready(PiSessionState()), observerB.latest)
        assertEquals(listOf(user, laterChunk), (observerA.latest as PiSessionEvent.Ready).session.messages)
        assertTrue(prompting.isCompleted)
        assertEquals(Result.Success(Unit), result)

        val finalMessage = text("assistant", "Final message")
        pipe.session(directory, "a", messages = listOf(user, finalMessage), isBusy = false, prompt = WirePrompt.Finished(prompt.id))
        pipe.flush()
        assertFalse(slowObserver.isCompleted)
        resumeObserver.value = true
        pipe.flush()
        assertTrue(slowObserver.isCompleted)
        assertEquals(PiSessionState(messages = listOf(user, finalMessage), isBusy = false, prompt = PiPromptState.Finished()), observed)
    }

    private fun mockApp(onBind: (ServiceConnection) -> Boolean): Application = mockk {
        every { packageName } returns "com.zoffl.mybot.app"
        every { startForegroundService(any()) } returns ComponentName("com.zoffl.mybot.app", PiProcessService::class.java.name)
        every { bindService(any(), any(), any<Int>()) } answers { onBind(secondArg()) }
        every { unbindService(any()) } just runs
    }

    private fun createGateway(app: Application, dispatchers: AppDispatchers): PiGateway {
        val connection = PiServiceConnection(app, dispatchers)
        val commands = PiCommandClient(connection, dispatchers)
        return PiGateway(commands, dispatchers)
    }

    private fun TestScope.observe(pipe: Pipe, directory: String): Observation {
        val events = mutableListOf<PiSessionEvent>()
        val job = backgroundScope.launch { pipe.gateway.observeSession(directory).collect { events += it } }
        return Observation(events, job)
    }

    private fun withPipe(test: suspend TestScope.(Pipe) -> Unit) = runTest {
        val pipe = Pipe(this)
        try {
            test(pipe)
        } finally {
            pipe.disconnect()
            pipe.flush()
        }
    }

    private fun text(role: String, text: String): PiMessage = PiMessage(
        role = when (role) {
            "user" -> PiMessageRole.User
            "assistant" -> PiMessageRole.Assistant
            "system" -> PiMessageRole.System
            "toolResult" -> PiMessageRole.ToolResult(null)
            else -> PiMessageRole.Other
        },
        parts = listOf(PiMessagePart.Text(text)),
    )

    private class Observation(val events: MutableList<PiSessionEvent>, val job: Job) {
        val latest: PiSessionEvent? get() = events.lastOrNull()
    }

    @Serializable
    private data class Command(val id: String, val cwd: String, val type: String, val promptId: String? = null)

    @Serializable
    private sealed interface WirePrompt {
        @Serializable @SerialName("running") data class Running(val id: String) : WirePrompt
        @Serializable @SerialName("stopping") data class Stopping(val id: String) : WirePrompt
        @Serializable @SerialName("finished") data class Finished(val id: String, val error: String? = null) : WirePrompt
    }

    @Serializable
    private data class WireContent(val type: String, val text: String? = null, val name: String? = null)

    @Serializable
    private data class WireMessage(
        val role: String,
        val content: List<WireContent>,
        val errorMessage: String? = null,
        val toolName: String? = null,
    )

    @Serializable
    private data class WireSession(
        val sessionId: String,
        val messages: List<WireMessage> = emptyList(),
        val partial: WireMessage? = null,
        val busy: Boolean = false,
        val prompt: WirePrompt? = null,
    )

    @Serializable
    private data class Frame<T>(
        val type: String,
        val id: String? = null,
        val cwd: String? = null,
        val sessionId: String? = null,
        val success: Boolean? = null,
        val error: String? = null,
        val data: T? = null,
        val message: WireMessage? = null,
    )

    private class Pipe(private val scope: TestScope) {
        private val outgoing = Channel<Command>(Channel.UNLIMITED)
        private val assembler = PiLineAssembler()
        private var boundConnection: ServiceConnection? = null
        private var clientReply: Messenger? = null
        private val server = Messenger(
            Handler(Looper.getMainLooper()) { message ->
                when (message.what) {
                    IPC_MSG_ATTACH -> clientReply = message.replyTo
                    IPC_MSG_LINE -> assembler.appendChunk(message)?.let {
                        outgoing.trySend(appJson.decodeFromString<Command>(it))
                    }
                }
                true
            },
        )
        private val io = StandardTestDispatcher(scope.testScheduler)
        private val dispatchers = mockk<AppDispatchers> { every { io } returns this@Pipe.io }
        private val app = mockk<Application> {
            every { packageName } returns "com.zoffl.mybot.app"
            every { startForegroundService(any()) } returns ComponentName("com.zoffl.mybot.app", PiProcessService::class.java.name)
            every { bindService(any(), any(), Context.BIND_AUTO_CREATE) } answers {
                boundConnection = secondArg()
                true
            }
            every { unbindService(any()) } just runs
        }
        val gateway = PiGateway(PiCommandClient(PiServiceConnection(app, dispatchers), dispatchers), dispatchers)

        fun connectAndReady() {
            flush()
            boundConnection!!.onServiceConnected(ComponentName("com.zoffl.mybot.app", "Pi"), server.binder)
            flush()
            assertNotNull(clientReply)
            sendReady(clientReply!!)
            flush()
        }

        fun flush() {
            repeat(3) {
                scope.runCurrent()
                shadowOf(Looper.getMainLooper()).idle()
            }
        }

        fun tryTakeCommand(): Command? = outgoing.tryReceive().getOrNull()

        fun takeCommand(): Command = outgoing.tryReceive().getOrThrow()

        fun takeGetState(directory: String): Command {
            val command = takeCommand()
            assertEquals("get_state", command.type)
            assertEquals(directory, command.cwd)
            return command
        }

        fun takeCloseSession(directory: String): Command {
            val command = takeCommand()
            assertEquals("close_session", command.type)
            assertEquals(directory, command.cwd)
            return command
        }

        fun takeCancellation(directory: String, promptId: String): Command {
            val command = takeCommand()
            assertEquals("cancel_prompt", command.type)
            assertEquals(directory, command.cwd)
            assertEquals(promptId, command.promptId)
            assertNotEquals(promptId, command.id)
            return command
        }

        fun sessionReply(
            command: Command,
            sessionId: String,
            messages: List<PiMessage> = emptyList(),
            isBusy: Boolean = false,
            prompt: WirePrompt? = null,
        ) = send(Frame("response", id = command.id, success = true, data = wireSession(sessionId, messages, isBusy, prompt)))

        fun session(
            directory: String,
            sessionId: String,
            messages: List<PiMessage> = emptyList(),
            isBusy: Boolean = false,
            prompt: WirePrompt? = null,
        ) = send(Frame("session", cwd = directory, data = wireSession(sessionId, messages, isBusy, prompt)))

        fun streamingMessage(directory: String, sessionId: String, message: PiMessage) =
            send(Frame<Unit>("message", cwd = directory, sessionId = sessionId, message = wireMessage(message)))

        fun acknowledge(command: Command) = send(Frame("response", id = command.id, success = true, data = Unit))

        fun replyWithoutPayload(command: Command) = send(Frame<Unit>("response", id = command.id, success = true))

        fun malformedReply(command: Command) = send(Frame("response", id = command.id, success = true, data = "invalid"))

        fun failedReply(command: Command, error: String) =
            send(Frame<Unit>("response", id = command.id, success = false, error = error))

        fun sendUnavailable(error: String) {
            sendUnavailable(clientReply!!, error)
        }

        fun disconnect() {
            boundConnection?.onServiceDisconnected(ComponentName("com.zoffl.mybot.app", "Pi"))
        }

        fun sendRaw(line: String) {
            sendLine(clientReply!!, line)
        }

        private inline fun <reified T> send(frame: Frame<T>) {
            sendRaw(appJson.encodeToString(frame))
        }

        private fun wireSession(
            sessionId: String,
            messages: List<PiMessage>,
            isBusy: Boolean,
            prompt: WirePrompt?,
        ) = WireSession(sessionId, messages.map(::wireMessage), busy = isBusy, prompt = prompt)

        private fun wireMessage(message: PiMessage) = WireMessage(
            role = when (message.role) {
                PiMessageRole.User -> "user"
                PiMessageRole.Assistant -> "assistant"
                PiMessageRole.System -> "system"
                is PiMessageRole.ToolResult -> "toolResult"
                PiMessageRole.Other -> "other"
            },
            content = message.parts.map { part ->
                when (part) {
                    is PiMessagePart.Text -> WireContent("text", text = part.text)
                    is PiMessagePart.ToolCall -> WireContent("toolCall", name = part.name)
                    PiMessagePart.Image -> WireContent("image")
                }
            },
            errorMessage = message.errorMessage,
            toolName = (message.role as? PiMessageRole.ToolResult)?.toolName,
        )
    }
}
