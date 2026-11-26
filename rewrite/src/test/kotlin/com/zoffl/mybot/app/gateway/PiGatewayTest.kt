package com.zoffl.mybot.app.gateway

import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.appJson
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PiGatewayTest {
    @Test
    fun deliversOutOfOrderRepliesByRequestId() = withPipe { pipe ->
        val replies = mutableMapOf<String, Result<PiSessionState, String>>()
        val first = launch { replies["a"] = pipe.gateway.openSession("/projects/a/chat") }
        val second = launch { replies["b"] = pipe.gateway.openSession("/projects/b/chat") }
        runCurrent()
        val requestA = pipe.takeCommand()
        val requestB = pipe.takeCommand()

        pipe.sessionReply(requestB, "b")
        pipe.sessionReply(requestB, "duplicate")
        runCurrent()
        assertTrue(second.isCompleted)
        assertFalse(first.isCompleted)
        assertEquals(Result.Success(PiSessionState("b")), replies["b"])

        val history = PiSessionState("a", messages = listOf(text("user", "Earlier prompt")))
        pipe.sessionReply(requestA, history)
        runCurrent()
        assertEquals(Result.Success(history), replies["a"])
        assertEquals(history, pipe.gateway.state.value.byDirectory[requestA.cwd])
    }

    @Test
    fun ignoresRepliesToCancelledAndTimedOutRequests() = withPipe { pipe ->
        val results = mutableListOf<Result<PiSessionState, String>>()
        val cancelled = launch { results += pipe.gateway.openSession("/projects/a/chat") }
        val timedOut = launch { results += pipe.gateway.openSession("/projects/b/chat") }
        runCurrent()
        val cancelledRequest = pipe.takeCommand()
        val timedOutRequest = pipe.takeCommand()
        cancelled.cancelAndJoin()
        advanceTimeBy(15_000)
        runCurrent()
        assertTrue(timedOut.isCompleted)
        assertEquals(listOf(Result.Failure("Pi did not reply in time.")), results)

        val next = launch { results += pipe.gateway.openSession("/projects/c/chat") }
        runCurrent()
        val nextRequest = pipe.takeCommand()
        pipe.sessionReply(cancelledRequest, "cancelled")
        pipe.sessionReply(timedOutRequest, "expired")
        runCurrent()
        assertFalse(next.isCompleted)

        pipe.sessionReply(nextRequest, "c")
        runCurrent()
        assertEquals(Result.Success(PiSessionState("c")), results.last())
    }

    @Test
    fun rejectsMalformedPayloadForOnlyTheMatchingRequest() = withPipe { pipe ->
        var session: Result<PiSessionState, String>? = null
        var prompt: Result<Unit, String>? = null
        launch { session = pipe.gateway.openSession("/projects/a/chat") }
        val prompting = launch { prompt = pipe.gateway.prompt("/projects/b/chat", "B") }
        runCurrent()
        val sessionCommand = pipe.takeCommand()
        val promptCommand = pipe.takeCommand()

        pipe.malformedReply(sessionCommand)
        runCurrent()
        assertEquals(Result.Failure("Invalid Pi RPC reply payload."), session)
        assertTrue(pipe.gateway.state.value.byDirectory.isEmpty())
        assertFalse(prompting.isCompleted)

        pipe.complete(promptCommand)
        runCurrent()
        assertEquals(Result.Success(Unit), prompt)
    }

    @Test
    fun rejectsMissingSessionPayload() = withPipe { pipe ->
        var result: Result<PiSessionState, String>? = null
        launch { result = pipe.gateway.openSession("/projects/a/chat") }
        runCurrent()

        pipe.replyWithoutPayload(pipe.takeCommand())
        runCurrent()

        assertEquals(Result.Failure("Pi RPC reply did not contain a payload."), result)
        assertTrue(pipe.gateway.state.value.byDirectory.isEmpty())
    }

    @Test
    fun anUnacknowledgedPromptTimesOutOnAnOpenConnection() = withPipe { pipe ->
        var result: Result<Unit, String>? = null
        val prompting = launch { result = pipe.gateway.prompt("/projects/a/chat", "A") }
        runCurrent()
        pipe.takeCommand()

        advanceTimeBy(15_000)
        runCurrent()

        assertTrue("The prompt request should stop waiting for acceptance", prompting.isCompleted)
        assertEquals(Result.Failure("Pi did not reply in time."), result)
        assertNull(pipe.gateway.state.value.error)
    }

    @Test
    fun routesMessagesBySessionAndRepliesByRequestAfterCallerCancels() = withPipe { pipe ->
        val directoryA = "/projects/a/chat"
        val directoryB = "/projects/b/chat"
        var resultA: Result<Unit, String>? = null
        var resultB: Result<Unit, String>? = null
        val first = launch { resultA = pipe.gateway.prompt(directoryA, "A") }
        val second = launch { resultB = pipe.gateway.prompt(directoryB, "B") }
        runCurrent()
        val promptA = pipe.takeCommand()
        val promptB = pipe.takeCommand()
        val sessionA = PiSessionState("a", messages = listOf(text("user", "A")), busy = true)
        val sessionB = PiSessionState("b", messages = listOf(text("user", "B")), busy = true)
        pipe.session(promptA, sessionA)
        pipe.session(promptB, sessionB)
        val partialA = text("assistant", "A1")
        val partialB = text("assistant", "B1")
        pipe.partial(promptB, "b", partialB)
        pipe.partial(promptA, "a", partialA)
        pipe.partial(promptB, "a", text("assistant", "Wrong session"))
        runCurrent()
        assertEquals(sessionA.copy(partial = partialA), pipe.gateway.state.value.byDirectory[directoryA])
        assertEquals(sessionB.copy(partial = partialB), pipe.gateway.state.value.byDirectory[directoryB])
        assertFalse(first.isCompleted)
        assertFalse(second.isCompleted)

        first.cancelAndJoin()
        advanceTimeBy(16_000)
        pipe.partial(promptA, "a", text("assistant", "A corrected"))
        pipe.partial(promptB, "b", text("assistant", "B corrected"))
        runCurrent()
        assertNull(resultA)
        assertEquals(text("assistant", "A corrected"), pipe.gateway.state.value.byDirectory[directoryA]?.partial)
        assertEquals(text("assistant", "B corrected"), pipe.gateway.state.value.byDirectory[directoryB]?.partial)
        assertFalse(second.isCompleted)

        val finalA = sessionA.copy(messages = sessionA.messages + text("assistant", "A finished"), busy = false)
        val finalB = sessionB.copy(messages = sessionB.messages + text("assistant", "B finished"), busy = false)
        pipe.session(promptA, finalA)
        pipe.complete(promptA)
        runCurrent()
        assertFalse(second.isCompleted)
        pipe.session(promptB, finalB)
        pipe.complete(promptB)
        runCurrent()
        assertTrue(second.isCompleted)
        assertEquals(Result.Success(Unit), resultB)
        assertEquals(finalA, pipe.gateway.state.value.byDirectory[directoryA])
        assertEquals(finalB, pipe.gateway.state.value.byDirectory[directoryB])
    }

    @Test
    fun aSlowObserverSeesFinalHistoryAndDoesNotBlockAnotherRequest() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        var result: Result<Unit, String>? = null
        val prompting = launch { result = pipe.gateway.prompt(directory, "A") }
        runCurrent()
        val prompt = pipe.takeCommand()
        val busy = PiSessionState("a", messages = listOf(text("user", "A")), busy = true)
        val partial = text("assistant", "first")
        pipe.session(prompt, busy)
        pipe.partial(prompt, "a", partial)
        runCurrent()
        val resumeObserver = MutableStateFlow(false)
        var observed: PiSessionState? = null
        val observer = launch {
            observed = pipe.gateway.state
                .map { it.byDirectory[directory] }
                .onEach { if (it?.partial == partial) resumeObserver.first { ready -> ready } }
                .first { it != null && !it.busy }
        }
        runCurrent()

        val later = text("assistant", "A replacement snapshot")
        pipe.partial(prompt, "a", later)
        var reply: Result<PiSessionState, String>? = null
        val query = launch { reply = pipe.gateway.openSession("/projects/b/chat") }
        runCurrent()
        pipe.sessionReply(pipe.takeCommand(), "b")
        runCurrent()
        assertTrue(query.isCompleted)
        assertEquals(Result.Success(PiSessionState("b")), reply)
        assertEquals(busy.copy(partial = later), pipe.gateway.state.value.byDirectory[directory])
        assertFalse(prompting.isCompleted)

        val expected = busy.copy(messages = busy.messages + text("assistant", "Final message"), busy = false)
        pipe.session(prompt, expected)
        pipe.complete(prompt)
        runCurrent()
        assertTrue(prompting.isCompleted)
        assertEquals(Result.Success(Unit), result)
        assertFalse(observer.isCompleted)
        resumeObserver.value = true
        runCurrent()
        assertTrue(observer.isCompleted)
        assertEquals(expected, observed)
    }

    @Test
    fun hostExitFailsPendingRequestsAndPreservesPartialPromptText() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        var result: Result<Unit, String>? = null
        val prompting = launch { result = pipe.gateway.prompt(directory, "A") }
        runCurrent()
        val prompt = pipe.takeCommand()
        val busy = PiSessionState("a", busy = true)
        val partial = text("assistant", "partial")
        pipe.session(prompt, busy)
        pipe.partial(prompt, "a", partial)
        var reply: Result<PiSessionState, String>? = null
        val query = launch { reply = pipe.gateway.openSession("/projects/b/chat") }
        runCurrent()
        pipe.takeCommand()
        pipe.incoming.close()
        runCurrent()

        val failure = Result.Failure("Pi closed its output.")
        assertTrue(query.isCompleted)
        assertTrue(prompting.isCompleted)
        assertEquals(failure, reply)
        assertEquals(failure, result)
        assertEquals(busy.copy(partial = partial, busy = false), pipe.gateway.state.value.byDirectory[directory])
        assertEquals(failure.error, pipe.gateway.state.value.error)
        assertEquals(failure, pipe.gateway.openSession("/projects/c/chat"))
    }

    private fun withPipe(test: suspend TestScope.(Pipe) -> Unit) = runTest {
        val pipe = Pipe(this)
        try {
            test(pipe)
        } finally {
            pipe.incoming.close()
            runCurrent()
        }
    }

    private fun text(role: String, text: String): PiMessage = PiMessage(role, listOf(PiMessageContent("text", text)))

    @Serializable
    private data class Command(val id: String, val cwd: String)

    @Serializable
    private data class Frame<T>(
        val type: String,
        val id: String? = null,
        val cwd: String? = null,
        val sessionId: String? = null,
        val success: Boolean? = null,
        val data: T? = null,
        val message: PiMessage? = null,
    )

    private class Pipe(scope: TestScope) {
        val incoming = Channel<String>(Channel.UNLIMITED)
        private val outgoing = Channel<Command>(Channel.UNLIMITED)
        private val io = StandardTestDispatcher(scope.testScheduler)
        private val dispatchers = mockk<AppDispatchers> {
            every { io } returns this@Pipe.io
        }
        private val host = mockk<PiHost> {
            coEvery { awaitRunning() } returns Result.Success(Unit)
            coEvery { readLine() } coAnswers {
                val line = incoming.receiveCatching().getOrNull()
                if (line == null) Result.Failure("Pi closed its output.") else Result.Success(line)
            }
            coEvery { writeLine(any()) } coAnswers {
                outgoing.send(appJson.decodeFromString<Command>(firstArg()))
                Result.Success(Unit)
            }
        }
        val gateway = PiGateway(host, dispatchers)

        fun takeCommand(): Command = outgoing.tryReceive().getOrThrow()

        fun sessionReply(command: Command, sessionId: String) = sessionReply(command, PiSessionState(sessionId))

        fun sessionReply(command: Command, state: PiSessionState) =
            send(Frame("response", id = command.id, success = true, data = state))

        fun session(command: Command, state: PiSessionState) = send(Frame("session", cwd = command.cwd, data = state))

        fun partial(command: Command, sessionId: String, message: PiMessage) =
            send(Frame<Unit>("message", cwd = command.cwd, sessionId = sessionId, message = message))

        fun complete(command: Command) = send(Frame("response", id = command.id, success = true, data = Unit))

        fun replyWithoutPayload(command: Command) = send(Frame<Unit>("response", id = command.id, success = true))

        fun malformedReply(command: Command) = send(Frame("response", id = command.id, success = true, data = "invalid"))

        private inline fun <reified T> send(frame: Frame<T>) {
            incoming.trySend(appJson.encodeToString(frame)).getOrThrow()
        }
    }
}
