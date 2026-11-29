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
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PiRpcClientTest {
    @Test
    fun deliversOutOfOrderRepliesByRequestId() = withPipe { pipe ->
        val replies = mutableMapOf<String, Result<PiSessionState, String>>()
        val first = launch { replies["a"] = pipe.rpcClient.openSession("/projects/a/chat") }
        val second = launch { replies["b"] = pipe.rpcClient.openSession("/projects/b/chat") }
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
    }

    @Test
    fun ignoresRepliesToCancelledAndTimedOutRequests() = withPipe { pipe ->
        val results = mutableListOf<Result<PiSessionState, String>>()
        val cancelled = launch { results += pipe.rpcClient.openSession("/projects/a/chat") }
        val timedOut = launch { results += pipe.rpcClient.openSession("/projects/b/chat") }
        runCurrent()
        val cancelledRequest = pipe.takeCommand()
        val timedOutRequest = pipe.takeCommand()
        cancelled.cancelAndJoin()
        advanceTimeBy(15_000)
        runCurrent()
        assertTrue(timedOut.isCompleted)
        assertEquals(listOf(Result.Failure("Pi did not reply in time.")), results)

        val next = launch { results += pipe.rpcClient.openSession("/projects/c/chat") }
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
        var prompt: Result<String, String>? = null
        launch { session = pipe.rpcClient.openSession("/projects/a/chat") }
        val prompting = launch { prompt = pipe.rpcClient.startPrompt("/projects/b/chat", "B") }
        runCurrent()
        val sessionCommand = pipe.takeCommand()
        val promptCommand = pipe.takeCommand()

        pipe.malformedReply(sessionCommand)
        runCurrent()
        assertEquals(Result.Failure("Invalid Pi RPC reply payload."), session)
        assertFalse(prompting.isCompleted)

        pipe.acknowledge(promptCommand)
        runCurrent()
        assertEquals(Result.Success(promptCommand.id), prompt)
    }

    @Test
    fun rejectsMissingSessionPayload() = withPipe { pipe ->
        var result: Result<PiSessionState, String>? = null
        launch { result = pipe.rpcClient.openSession("/projects/a/chat") }
        runCurrent()

        pipe.replyWithoutPayload(pipe.takeCommand())
        runCurrent()

        assertEquals(Result.Failure("Pi RPC reply did not contain a payload."), result)
    }

    @Test
    fun anUnacknowledgedPromptTimesOutWithoutClosingEvents() = withPipe { pipe ->
        var result: Result<String, String>? = null
        val prompting = launch { result = pipe.rpcClient.startPrompt("/projects/a/chat", "A") }
        runCurrent()
        val command = pipe.takeCommand()

        advanceTimeBy(15_000)
        runCurrent()

        assertTrue("The prompt request should stop waiting for acceptance", prompting.isCompleted)
        assertEquals(Result.Failure("Pi did not reply in time."), result)

        val session = PiSessionState("a")
        pipe.session(command, session)
        runCurrent()
        assertEquals(Result.Success(PiEvent.SessionUpdated("/projects/a/chat", session)), pipe.rpcClient.receiveEvent())
    }

    @Test
    fun receiveEventDeliversSessionAndStreamingUpdatesInOrderAndFailsAfterDrainingOnHostExit() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        var promptResult: Result<String, String>? = null
        launch { promptResult = pipe.rpcClient.startPrompt(directory, "A") }
        runCurrent()
        val prompt = pipe.takeCommand()
        val busy = PiSessionState("a", isBusy = true, prompt = PiPromptState.Running(prompt.id))
        val streamingMessage = text("assistant", "partial")
        pipe.session(prompt, busy)
        pipe.acknowledge(prompt)
        pipe.streamingMessage(prompt, "a", streamingMessage)
        var pendingOpen: Result<PiSessionState, String>? = null
        val opening = launch { pendingOpen = pipe.rpcClient.openSession("/projects/b/chat") }
        runCurrent()
        pipe.takeCommand()
        pipe.incoming.close()
        runCurrent()

        val failure = Result.Failure("Pi closed its output.")
        assertTrue(opening.isCompleted)
        assertEquals(failure, pendingOpen)
        assertEquals(Result.Success(prompt.id), promptResult)
        assertEquals(Result.Success(PiEvent.SessionUpdated(directory, busy)), pipe.rpcClient.receiveEvent())
        assertEquals(
            Result.Success(PiEvent.StreamingMessageUpdated(directory, "a", streamingMessage)),
            pipe.rpcClient.receiveEvent(),
        )
        assertEquals(failure, pipe.rpcClient.receiveEvent())
        assertEquals(failure, pipe.rpcClient.openSession("/projects/c/chat"))
    }

    @Test
    fun unreadEventsDoNotBlockConcurrentRpcRequests() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        launch { pipe.rpcClient.startPrompt(directory, "A") }
        runCurrent()
        val prompt = pipe.takeCommand()
        val busy = PiSessionState("a", isBusy = true, prompt = PiPromptState.Running(prompt.id))
        pipe.session(prompt, busy)
        pipe.acknowledge(prompt)
        repeat(5) { index -> pipe.streamingMessage(prompt, "a", text("assistant", "chunk $index")) }

        var reply: Result<PiSessionState, String>? = null
        val query = launch { reply = pipe.rpcClient.openSession("/projects/b/chat") }
        runCurrent()
        pipe.sessionReply(pipe.takeCommand(), "b")
        runCurrent()

        assertTrue(query.isCompleted)
        assertEquals(Result.Success(PiSessionState("b")), reply)
    }

    @Test
    fun overlappingCancellationsCompleteByRequestId() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val results = mutableMapOf<Int, Result<Unit, String>>()

        repeat(10) { index -> launch { results[index] = pipe.rpcClient.cancelPrompt(directory, "p1") } }
        runCurrent()
        val cancellations = List(10) { pipe.takeCancellation(directory, "p1") }
        assertEquals(10, cancellations.map { it.id }.toSet().size)
        assertTrue(results.isEmpty())

        for ((index, cancel) in cancellations.withIndex().reversed()) {
            pipe.acknowledge(cancel)
            runCurrent()
            assertEquals(Result.Success(Unit), results[index])
            assertEquals(cancellations.size - index, results.size)
        }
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

    @Serializable
    private data class Command(val id: String, val cwd: String, val type: String, val promptId: String? = null)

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
    private data class WireSessionState(
        val sessionId: String,
        val messages: List<WireMessage> = emptyList(),
        val partial: WireMessage? = null,
        val busy: Boolean = false,
        val prompt: PiPromptState? = null,
    )

    @Serializable
    private data class Frame<T>(
        val type: String,
        val id: String? = null,
        val cwd: String? = null,
        val sessionId: String? = null,
        val success: Boolean? = null,
        val data: T? = null,
        val message: WireMessage? = null,
    )

    private class Pipe(scope: TestScope) {
        val incoming = Channel<String>(Channel.UNLIMITED)
        private val outgoing = Channel<Command>(Channel.UNLIMITED)
        private val io = StandardTestDispatcher(scope.testScheduler)
        private val dispatchers = mockk<AppDispatchers> {
            every { io } returns this@Pipe.io
        }
        private val process = mockk<PiHostProcess> {
            coEvery { awaitReady() } returns Result.Success(Unit)
            coEvery { readLine() } coAnswers {
                val line = incoming.receiveCatching().getOrNull()
                if (line == null) Result.Failure("Pi closed its output.") else Result.Success(line)
            }
            coEvery { writeLine(any()) } coAnswers {
                outgoing.send(appJson.decodeFromString<Command>(firstArg()))
                Result.Success(Unit)
            }
        }
        val rpcClient = PiRpcClient(process, dispatchers)

        fun takeCommand(): Command = outgoing.tryReceive().getOrThrow()

        fun takeCancellation(directory: String, promptId: String): Command {
            val command = takeCommand()
            assertEquals("cancel_prompt", command.type)
            assertEquals(directory, command.cwd)
            assertEquals(promptId, command.promptId)
            assertNotEquals(promptId, command.id)
            return command
        }

        fun sessionReply(command: Command, sessionId: String) = sessionReply(command, PiSessionState(sessionId))

        fun sessionReply(command: Command, state: PiSessionState) =
            send(Frame("response", id = command.id, success = true, data = wireSession(state)))

        fun session(command: Command, state: PiSessionState) =
            send(Frame("session", cwd = command.cwd, data = wireSession(state)))

        fun streamingMessage(command: Command, sessionId: String, message: PiMessage) =
            send(Frame<Unit>("message", cwd = command.cwd, sessionId = sessionId, message = wireMessage(message)))

        private fun wireSession(state: PiSessionState): WireSessionState = WireSessionState(
            sessionId = state.sessionId,
            messages = state.messages.map(::wireMessage),
            partial = state.streamingMessage?.let(::wireMessage),
            busy = state.isBusy,
            prompt = state.prompt,
        )

        private fun wireMessage(message: PiMessage): WireMessage = WireMessage(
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

        fun acknowledge(command: Command) = send(Frame("response", id = command.id, success = true, data = Unit))

        fun replyWithoutPayload(command: Command) = send(Frame<Unit>("response", id = command.id, success = true))

        fun malformedReply(command: Command) = send(Frame("response", id = command.id, success = true, data = "invalid"))

        private inline fun <reified T> send(frame: Frame<T>) {
            incoming.trySend(appJson.encodeToString(frame)).getOrThrow()
        }
    }
}
