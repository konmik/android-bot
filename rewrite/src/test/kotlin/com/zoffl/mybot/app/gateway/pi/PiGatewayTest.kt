package com.zoffl.mybot.app.gateway.pi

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
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
        assertEquals(history, pipe.currentSnapshot().sessionsByDirectory[requestA.cwd])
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
        var prompt: Result<String, String>? = null
        launch { session = pipe.gateway.openSession("/projects/a/chat") }
        val prompting = launch { prompt = pipe.gateway.startPrompt("/projects/b/chat", "B") }
        runCurrent()
        val sessionCommand = pipe.takeCommand()
        val promptCommand = pipe.takeCommand()

        pipe.malformedReply(sessionCommand)
        runCurrent()
        assertEquals(Result.Failure("Invalid Pi RPC reply payload."), session)
        assertTrue(pipe.currentSnapshot().sessionsByDirectory.isEmpty())
        assertFalse(prompting.isCompleted)

        pipe.acknowledge(promptCommand)
        runCurrent()
        assertEquals(Result.Success(promptCommand.id), prompt)
    }

    @Test
    fun rejectsMissingSessionPayload() = withPipe { pipe ->
        var result: Result<PiSessionState, String>? = null
        launch { result = pipe.gateway.openSession("/projects/a/chat") }
        runCurrent()

        pipe.replyWithoutPayload(pipe.takeCommand())
        runCurrent()

        assertEquals(Result.Failure("Pi RPC reply did not contain a payload."), result)
        assertTrue(pipe.currentSnapshot().sessionsByDirectory.isEmpty())
    }

    @Test
    fun anUnacknowledgedPromptTimesOutWithoutClosingUpdates() = withPipe { pipe ->
        var result: Result<String, String>? = null
        val prompting = launch { result = pipe.gateway.startPrompt("/projects/a/chat", "A") }
        runCurrent()
        val command = pipe.takeCommand()

        advanceTimeBy(15_000)
        runCurrent()

        assertTrue("The prompt request should stop waiting for acceptance", prompting.isCompleted)
        assertEquals(Result.Failure("Pi did not reply in time."), result)
        assertNull(pipe.currentSnapshot().connectionError)

        val session = PiSessionState("a")
        pipe.session(command, session)
        runCurrent()
        assertEquals(session, pipe.currentSnapshot().sessionsByDirectory["/projects/a/chat"])
    }

    @Test
    fun acknowledgesThePromptEvenWhenExecutionFailsBeforeTheCallerResumes() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        var result: Result<String, String>? = null
        launch { result = pipe.gateway.startPrompt(directory, "A") }
        runCurrent()
        val prompt = pipe.takeCommand()
        val finished = PiSessionState("a", prompt = PiPromptState.Finished(prompt.id, "Provider failed."))

        pipe.session(prompt, PiSessionState("a", isBusy = true, prompt = PiPromptState.Running(prompt.id)))
        pipe.acknowledge(prompt)
        pipe.session(prompt, finished)
        runCurrent()

        assertEquals(Result.Success(prompt.id), result)
        assertEquals(finished, pipe.currentSnapshot().sessionsByDirectory[directory])
    }

    @Test
    fun foldsStreamingUpdatesIntoFullSnapshotsAfterAcceptanceAndCallerCancellation() = withPipe { pipe ->
        val directoryA = "/projects/a/chat"
        val directoryB = "/projects/b/chat"
        var resultA: Result<String, String>? = null
        var resultB: Result<String, String>? = null
        val first = launch { resultA = pipe.gateway.startPrompt(directoryA, "A") }
        val second = launch { resultB = pipe.gateway.startPrompt(directoryB, "B") }
        runCurrent()
        val promptA = pipe.takeCommand()
        val promptB = pipe.takeCommand()
        val userA = text("user", "A")
        val userB = text("user", "B")
        val sessionA = PiSessionState(
            "a", messages = listOf(userA), isBusy = true, prompt = PiPromptState.Running(promptA.id),
        )
        val sessionB = PiSessionState(
            "b", messages = listOf(userB), isBusy = true, prompt = PiPromptState.Running(promptB.id),
        )
        pipe.session(promptA, sessionA)
        pipe.session(promptB, sessionB)
        val streamingA = text("assistant", "A1")
        val streamingB = text("assistant", "B1")
        pipe.streamingMessage(promptB, "b", streamingB)
        pipe.streamingMessage(promptA, "a", streamingA)
        pipe.streamingMessage(promptB, "a", text("assistant", "Wrong session"))
        runCurrent()
        assertEquals(
            sessionA.copy(messages = listOf(userA, streamingA)),
            pipe.currentSnapshot().sessionsByDirectory[directoryA],
        )
        assertEquals(
            sessionB.copy(messages = listOf(userB, streamingB)),
            pipe.currentSnapshot().sessionsByDirectory[directoryB],
        )
        assertFalse(first.isCompleted)
        assertFalse(second.isCompleted)

        first.cancelAndJoin()
        pipe.acknowledge(promptA)
        pipe.acknowledge(promptB)
        runCurrent()
        assertTrue(second.isCompleted)
        assertEquals(Result.Success(promptB.id), resultB)

        advanceTimeBy(16_000)
        val correctedA = text("assistant", "A corrected")
        val correctedB = text("assistant", "B corrected")
        pipe.streamingMessage(promptA, "a", correctedA)
        pipe.streamingMessage(promptB, "b", correctedB)
        runCurrent()
        assertNull(resultA)
        assertEquals(
            listOf(userA, correctedA),
            pipe.currentSnapshot().sessionsByDirectory[directoryA]?.messages,
        )
        assertEquals(
            listOf(userB, correctedB),
            pipe.currentSnapshot().sessionsByDirectory[directoryB]?.messages,
        )
        assertTrue(pipe.currentSnapshot().sessionsByDirectory[directoryB]?.isBusy == true)

        val finalA = sessionA.copy(
            messages = listOf(userA, text("assistant", "A finished")),
            isBusy = false,
            prompt = PiPromptState.Finished(promptA.id),
        )
        val finalB = sessionB.copy(isBusy = false, prompt = PiPromptState.Finished(promptB.id, "Model failed."))
        pipe.session(promptA, finalA)
        pipe.session(promptB, finalB)
        runCurrent()
        assertEquals(Result.Success(promptB.id), resultB)
        assertEquals(finalA, pipe.currentSnapshot().sessionsByDirectory[directoryA])
        assertEquals(finalB, pipe.currentSnapshot().sessionsByDirectory[directoryB])
    }

    @Test
    fun aSlowObserverSeesFinalHistoryAndDoesNotBlockAnotherRequest() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        var result: Result<String, String>? = null
        val prompting = launch { result = pipe.gateway.startPrompt(directory, "A") }
        runCurrent()
        val prompt = pipe.takeCommand()
        val user = text("user", "A")
        val busy = PiSessionState(
            "a", messages = listOf(user), isBusy = true, prompt = PiPromptState.Running(prompt.id),
        )
        val firstChunk = text("assistant", "first")
        pipe.session(prompt, busy)
        pipe.acknowledge(prompt)
        pipe.streamingMessage(prompt, "a", firstChunk)
        runCurrent()
        val resumeObserver = MutableStateFlow(false)
        var observed: PiSessionState? = null
        val observer = launch {
            observed = pipe.gateway.updates
                .map { it.sessionsByDirectory[directory] }
                .onEach { if (it?.messages?.lastOrNull() == firstChunk) resumeObserver.first { ready -> ready } }
                .first { it != null && !it.isBusy }
        }
        runCurrent()

        val laterChunk = text("assistant", "A replacement snapshot")
        pipe.streamingMessage(prompt, "a", laterChunk)
        var reply: Result<PiSessionState, String>? = null
        val query = launch { reply = pipe.gateway.openSession("/projects/b/chat") }
        runCurrent()
        pipe.sessionReply(pipe.takeCommand(), "b")
        runCurrent()
        assertTrue(query.isCompleted)
        assertEquals(Result.Success(PiSessionState("b")), reply)
        assertEquals(
            busy.copy(messages = listOf(user, laterChunk)),
            pipe.currentSnapshot().sessionsByDirectory[directory],
        )
        assertTrue(prompting.isCompleted)
        assertEquals(Result.Success(prompt.id), result)

        val expected = busy.copy(
            messages = listOf(user, text("assistant", "Final message")),
            isBusy = false,
            prompt = PiPromptState.Finished(prompt.id, "Model failed."),
        )
        pipe.session(prompt, expected)
        runCurrent()
        assertFalse(observer.isCompleted)
        resumeObserver.value = true
        runCurrent()
        assertTrue(observer.isCompleted)
        assertEquals(expected, observed)
    }

    @Test
    fun retriesCancellationWhileThePromptIsStillStopping() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val prompt = acceptPrompt(pipe, directory)

        var stopped: Result<Unit, String>? = null
        launch { stopped = pipe.gateway.cancelPrompt(directory, prompt.id) }
        runCurrent()
        val cancel = pipe.takeCancellation(directory, prompt.id)

        val stopping = PiSessionState("a", isBusy = true, prompt = PiPromptState.Stopping(prompt.id))
        pipe.session(prompt, stopping)
        advanceTimeBy(15_000)
        runCurrent()
        assertEquals(Result.Failure("Pi did not reply in time."), stopped)
        assertEquals(stopping, pipe.currentSnapshot().sessionsByDirectory[directory])

        var retried: Result<Unit, String>? = null
        val retry = launch { retried = pipe.gateway.cancelPrompt(directory, prompt.id) }
        runCurrent()
        val retryCancel = pipe.takeCancellation(directory, prompt.id)
        assertNotEquals(cancel.id, retryCancel.id)
        pipe.acknowledge(cancel)
        runCurrent()
        assertFalse(retry.isCompleted)
        assertEquals(stopping, pipe.currentSnapshot().sessionsByDirectory[directory])

        val finished = stopping.copy(isBusy = false, prompt = PiPromptState.Finished(prompt.id))
        pipe.session(prompt, finished)
        pipe.acknowledge(retryCancel)
        runCurrent()
        assertEquals(Result.Success(Unit), retried)
        assertEquals(finished, pipe.currentSnapshot().sessionsByDirectory[directory])
    }

    @Test
    fun cancellationWhileIdleLeavesTheSessionStateUnchanged() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val idle = PiSessionState("a")
        launch { assertEquals(Result.Success(idle), pipe.gateway.openSession(directory)) }
        runCurrent()
        pipe.sessionReply(pipe.takeCommand(), idle)
        runCurrent()

        var result: Result<Unit, String>? = null
        launch { result = pipe.gateway.cancelPrompt(directory, "previous-prompt") }
        runCurrent()
        val cancel = pipe.takeCancellation(directory, "previous-prompt")
        pipe.acknowledge(cancel)
        runCurrent()

        assertEquals(Result.Success(Unit), result)
        assertEquals(PiSessionsSnapshot(sessionsByDirectory = mapOf(directory to idle)), pipe.currentSnapshot())
    }

    @Test
    fun overlappingCancellationsCompleteByRequestId() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val prompt = acceptPrompt(pipe, directory)
        val results = mutableMapOf<Int, Result<Unit, String>>()

        repeat(10) { index -> launch { results[index] = pipe.gateway.cancelPrompt(directory, prompt.id) } }
        runCurrent()
        val cancellations = List(10) { pipe.takeCancellation(directory, prompt.id) }
        assertEquals(10, cancellations.map { it.id }.toSet().size)
        assertTrue(results.isEmpty())

        val finished = PiSessionState("a", prompt = PiPromptState.Finished(prompt.id))
        pipe.session(prompt, finished)
        for ((index, cancel) in cancellations.withIndex().reversed()) {
            pipe.acknowledge(cancel)
            runCurrent()
            assertEquals(Result.Success(Unit), results[index])
            assertEquals(cancellations.size - index, results.size)
        }
        assertEquals(finished, pipe.currentSnapshot().sessionsByDirectory[directory])
    }

    @Test
    fun openSessionWithPartialFoldsAndReplacesWithoutDuplicating() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val user = text("user", "Hello")
        val initialPartial = text("assistant", "Hel")
        val updatedPartial = text("assistant", "Hello there")
        var reply: Result<PiSessionState, String>? = null
        launch { reply = pipe.gateway.openSession(directory) }
        runCurrent()
        val request = pipe.takeCommand()

        pipe.sessionReply(
            request,
            PiSessionState("a", messages = listOf(user), isBusy = true, prompt = PiPromptState.Running("p1")),
            partial = initialPartial,
        )
        runCurrent()
        assertEquals(
            Result.Success(
                PiSessionState(
                    "a",
                    messages = listOf(user, initialPartial),
                    isBusy = true,
                    prompt = PiPromptState.Running("p1"),
                ),
            ),
            reply,
        )

        pipe.streamingMessage(request, "a", updatedPartial)
        runCurrent()
        assertEquals(
            listOf(user, updatedPartial),
            pipe.currentSnapshot().sessionsByDirectory[directory]?.messages,
        )
    }

    @Test
    fun hostExitFailsPendingRequestsAndPreservesPartialPromptInMessages() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        var result: Result<String, String>? = null
        val prompting = launch { result = pipe.gateway.startPrompt(directory, "A") }
        runCurrent()
        val prompt = pipe.takeCommand()
        val busy = PiSessionState("a", isBusy = true, prompt = PiPromptState.Running(prompt.id))
        val streaming = text("assistant", "partial")
        pipe.session(prompt, busy)
        pipe.acknowledge(prompt)
        pipe.streamingMessage(prompt, "a", streaming)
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
        assertEquals(Result.Success(prompt.id), result)
        assertEquals(
            PiSessionState("a", messages = listOf(streaming), isBusy = false, prompt = null),
            pipe.currentSnapshot().sessionsByDirectory[directory],
        )
        assertEquals(failure.error, pipe.currentSnapshot().connectionError)
        assertEquals(failure, pipe.gateway.openSession("/projects/c/chat"))
    }

    private fun TestScope.acceptPrompt(pipe: Pipe, directory: String): Command {
        var accepted: Result<String, String>? = null
        launch { accepted = pipe.gateway.startPrompt(directory, "A") }
        runCurrent()
        val prompt = pipe.takeCommand()
        pipe.session(prompt, PiSessionState("a", isBusy = true, prompt = PiPromptState.Running(prompt.id)))
        pipe.acknowledge(prompt)
        runCurrent()
        assertEquals(Result.Success(prompt.id), accepted)
        return prompt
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
    private sealed interface WirePromptState {
        @Serializable
        @SerialName("running")
        data class Running(val id: String) : WirePromptState

        @Serializable
        @SerialName("stopping")
        data class Stopping(val id: String) : WirePromptState

        @Serializable
        @SerialName("finished")
        data class Finished(val id: String, val error: String? = null) : WirePromptState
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
    private data class WireSessionState(
        val sessionId: String,
        val messages: List<WireMessage> = emptyList(),
        val partial: WireMessage? = null,
        val busy: Boolean = false,
        val prompt: WirePromptState? = null,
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
        val gateway = PiGateway(process, dispatchers)

        suspend fun currentSnapshot(): PiSessionsSnapshot = gateway.updates.first()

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

        fun sessionReply(command: Command, state: PiSessionState, partial: PiMessage? = null) =
            send(Frame("response", id = command.id, success = true, data = wireSession(state, partial)))

        fun session(command: Command, state: PiSessionState, partial: PiMessage? = null) =
            send(Frame("session", cwd = command.cwd, data = wireSession(state, partial)))

        fun streamingMessage(command: Command, sessionId: String, message: PiMessage) =
            send(Frame<Unit>("message", cwd = command.cwd, sessionId = sessionId, message = wireMessage(message)))

        private fun wireSession(state: PiSessionState, partial: PiMessage?): WireSessionState = WireSessionState(
            sessionId = state.sessionId,
            messages = state.messages.map(::wireMessage),
            partial = partial?.let(::wireMessage),
            busy = state.isBusy,
            prompt = state.prompt?.let(::wirePrompt),
        )

        private fun wirePrompt(prompt: PiPromptState): WirePromptState = when (prompt) {
            is PiPromptState.Running -> WirePromptState.Running(prompt.id)
            is PiPromptState.Stopping -> WirePromptState.Stopping(prompt.id)
            is PiPromptState.Finished -> WirePromptState.Finished(prompt.id, prompt.error)
        }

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
