package com.zoffl.mybot.app.gateway.pi

import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.appJson
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PiGatewayTest {
    @Test
    fun unobservedSessionsDoNotOpenAndIgnoreStrayUpdates() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        runCurrent()
        assertNull(pipe.tryTakeCommand())

        val stray = PiSessionState("stray", isBusy = true, prompt = PiPromptState.Running("p1"))
        pipe.session(directory, stray)
        pipe.streamingMessage(directory, "stray", text("assistant", "ignored"))
        runCurrent()

        val observer = observe(pipe, directory)
        runCurrent()
        val request = pipe.takeGetState(directory)
        assertTrue(observer.events.isEmpty())

        val fresh = PiSessionState("fresh")
        pipe.sessionReply(request, fresh)
        runCurrent()
        assertEquals(listOf(PiSessionEvent.Ready(fresh)), observer.events)
    }

    @Test
    fun cancellingLastObserverClosesSessionAndReobservingReopens() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val first = observe(pipe, directory)
        runCurrent()
        pipe.sessionReply(pipe.takeGetState(directory), "s1")
        runCurrent()
        assertEquals(PiSessionEvent.Ready(PiSessionState("s1")), first.latest)

        first.job.cancel()
        runCurrent()
        val close = pipe.takeCloseSession(directory)
        pipe.acknowledge(close)
        first.job.join()

        pipe.session(directory, PiSessionState("stale"))
        runCurrent()

        val second = observe(pipe, directory)
        runCurrent()
        val reopen = pipe.takeGetState(directory)
        assertTrue(second.events.isEmpty())

        pipe.sessionReply(reopen, "s2")
        runCurrent()
        assertEquals(listOf(PiSessionEvent.Ready(PiSessionState("s2"))), second.events)
    }

    @Test
    fun overlappingObserversShareOneOpenSessionAndCloseOnlyAfterAllLeave() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val first = observe(pipe, directory)
        runCurrent()
        pipe.sessionReply(pipe.takeGetState(directory), "s1")
        runCurrent()

        val second = observe(pipe, directory)
        runCurrent()
        assertNull(pipe.tryTakeCommand())
        assertEquals(PiSessionEvent.Ready(PiSessionState("s1")), first.latest)
        assertEquals(PiSessionEvent.Ready(PiSessionState("s1")), second.latest)

        first.job.cancelAndJoin()
        runCurrent()
        assertNull(pipe.tryTakeCommand())

        val updated = PiSessionState("s1", messages = listOf(text("assistant", "Still live")))
        pipe.session(directory, updated)
        runCurrent()
        assertEquals(PiSessionEvent.Ready(updated), second.latest)

        second.job.cancel()
        runCurrent()
        val close = pipe.takeCloseSession(directory)
        pipe.acknowledge(close)
        second.job.join()
    }

    @Test
    fun cancellingWhileGetStateIsInFlightStillSendsCloseSession() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val observer = observe(pipe, directory)
        runCurrent()
        val pendingGetState = pipe.takeGetState(directory)

        observer.job.cancel()
        runCurrent()
        val close = pipe.takeCloseSession(directory)
        pipe.acknowledge(close)
        observer.job.join()

        pipe.sessionReply(pendingGetState, "late")
        runCurrent()

        val next = observe(pipe, directory)
        runCurrent()
        val freshRequest = pipe.takeGetState(directory)
        assertTrue(next.events.isEmpty())

        pipe.sessionReply(freshRequest, "fresh")
        runCurrent()
        assertEquals(listOf(PiSessionEvent.Ready(PiSessionState("fresh"))), next.events)
    }

    @Test
    fun deliversOutOfOrderRepliesByRequestId() = withPipe { pipe ->
        val first = observe(pipe, "/projects/a/chat")
        val second = observe(pipe, "/projects/b/chat")
        runCurrent()
        val requestA = pipe.takeGetState("/projects/a/chat")
        val requestB = pipe.takeGetState("/projects/b/chat")

        pipe.sessionReply(requestB, "b")
        pipe.sessionReply(requestB, "duplicate")
        runCurrent()
        assertEquals(listOf(PiSessionEvent.Ready(PiSessionState("b"))), second.events)
        assertTrue(first.events.isEmpty())

        val history = PiSessionState("a", messages = listOf(text("user", "Earlier prompt")))
        pipe.sessionReply(requestA, history)
        runCurrent()
        assertEquals(listOf(PiSessionEvent.Ready(history)), first.events)
    }

    @Test
    fun ignoresRepliesToCancelledAndTimedOutRequests() = withPipe { pipe ->
        val cancelled = observe(pipe, "/projects/a/chat")
        val timedOut = observe(pipe, "/projects/b/chat")
        runCurrent()
        val cancelledRequest = pipe.takeGetState("/projects/a/chat")
        val timedOutRequest = pipe.takeGetState("/projects/b/chat")

        cancelled.job.cancel()
        runCurrent()
        pipe.acknowledge(pipe.takeCloseSession("/projects/a/chat"))
        cancelled.job.join()

        advanceTimeBy(15_000)
        runCurrent()
        assertEquals(listOf(PiSessionEvent.OpenFailed("Pi did not reply in time.")), timedOut.events)

        val next = observe(pipe, "/projects/c/chat")
        runCurrent()
        val nextRequest = pipe.takeGetState("/projects/c/chat")
        pipe.sessionReply(cancelledRequest, "cancelled")
        pipe.sessionReply(timedOutRequest, "expired")
        runCurrent()
        assertTrue(next.events.isEmpty())
        assertEquals(listOf(PiSessionEvent.OpenFailed("Pi did not reply in time.")), timedOut.events)

        pipe.sessionReply(nextRequest, "c")
        runCurrent()
        assertEquals(listOf(PiSessionEvent.Ready(PiSessionState("c"))), next.events)
    }

    @Test
    fun rejectsMalformedPayloadForOnlyTheMatchingRequest() = withPipe { pipe ->
        val observer = observe(pipe, "/projects/a/chat")
        var prompt: Result<String, String>? = null
        val prompting = launch { prompt = pipe.gateway.startPrompt("/projects/b/chat", "B") }
        runCurrent()
        val sessionCommand = pipe.takeGetState("/projects/a/chat")
        val promptCommand = pipe.takeCommand()

        pipe.malformedReply(sessionCommand)
        runCurrent()
        assertEquals(listOf(PiSessionEvent.OpenFailed("Invalid Pi RPC reply payload.")), observer.events)
        assertFalse(prompting.isCompleted)

        pipe.acknowledge(promptCommand)
        runCurrent()
        assertEquals(Result.Success(promptCommand.id), prompt)
    }

    @Test
    fun rejectsMissingSessionPayload() = withPipe { pipe ->
        val observer = observe(pipe, "/projects/a/chat")
        runCurrent()

        pipe.replyWithoutPayload(pipe.takeGetState("/projects/a/chat"))
        runCurrent()

        assertEquals(
            listOf(PiSessionEvent.OpenFailed("Pi RPC reply did not contain a payload.")),
            observer.events,
        )
    }

    @Test
    fun anUnacknowledgedPromptTimesOutWithoutClosingUpdates() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val observer = openObservedSession(pipe, directory, PiSessionState("a"))
        var result: Result<String, String>? = null
        val prompting = launch { result = pipe.gateway.startPrompt(directory, "A") }
        runCurrent()
        val command = pipe.takeCommand()

        advanceTimeBy(15_000)
        runCurrent()

        assertTrue("The prompt request should stop waiting for acceptance", prompting.isCompleted)
        assertEquals(Result.Failure("Pi did not reply in time."), result)
        assertEquals(PiSessionEvent.Ready(PiSessionState("a")), observer.latest)

        val updated = PiSessionState("a", messages = listOf(text("assistant", "Still connected")))
        pipe.session(command, updated)
        runCurrent()
        assertEquals(PiSessionEvent.Ready(updated), observer.latest)
    }

    @Test
    fun acknowledgesThePromptEvenWhenExecutionFailsBeforeTheCallerResumes() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val observer = openObservedSession(pipe, directory, PiSessionState("a"))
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
        assertEquals(PiSessionEvent.Ready(finished), observer.latest)
    }

    @Test
    fun foldsStreamingUpdatesIntoFullSnapshotsAfterAcceptanceAndCallerCancellation() = withPipe { pipe ->
        val directoryA = "/projects/a/chat"
        val directoryB = "/projects/b/chat"
        val observerA = openObservedSession(pipe, directoryA, PiSessionState("a"))
        val observerB = openObservedSession(pipe, directoryB, PiSessionState("b"))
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
            PiSessionEvent.Ready(sessionA.copy(messages = listOf(userA, streamingA))),
            observerA.latest,
        )
        assertEquals(
            PiSessionEvent.Ready(sessionB.copy(messages = listOf(userB, streamingB))),
            observerB.latest,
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
            (observerA.latest as PiSessionEvent.Ready).session.messages,
        )
        assertEquals(
            listOf(userB, correctedB),
            (observerB.latest as PiSessionEvent.Ready).session.messages,
        )
        assertTrue((observerB.latest as PiSessionEvent.Ready).session.isBusy)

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
        assertEquals(PiSessionEvent.Ready(finalA), observerA.latest)
        assertEquals(PiSessionEvent.Ready(finalB), observerB.latest)
    }

    @Test
    fun aSlowObserverSeesFinalHistoryAndDoesNotBlockAnotherRequest() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val observerA = openObservedSession(pipe, directory, PiSessionState("a"))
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
        val slowObserver = launch {
            observed = pipe.gateway.observeSession(directory)
                .mapNotNull { (it as? PiSessionEvent.Ready)?.session }
                .onEach { if (it.messages.lastOrNull() == firstChunk) resumeObserver.first { ready -> ready } }
                .first { !it.isBusy }
        }
        runCurrent()

        val laterChunk = text("assistant", "A replacement snapshot")
        pipe.streamingMessage(prompt, "a", laterChunk)
        val observerB = observe(pipe, "/projects/b/chat")
        runCurrent()
        pipe.sessionReply(pipe.takeGetState("/projects/b/chat"), "b")
        runCurrent()
        assertEquals(PiSessionEvent.Ready(PiSessionState("b")), observerB.latest)
        assertEquals(
            PiSessionEvent.Ready(busy.copy(messages = listOf(user, laterChunk))),
            observerA.latest,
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
        assertFalse(slowObserver.isCompleted)
        resumeObserver.value = true
        runCurrent()
        assertTrue(slowObserver.isCompleted)
        assertEquals(expected, observed)
    }

    @Test
    fun retriesCancellationWhileThePromptIsStillStopping() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val observer = openObservedSession(pipe, directory, PiSessionState("a"))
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
        assertEquals(PiSessionEvent.Ready(stopping), observer.latest)

        var retried: Result<Unit, String>? = null
        val retry = launch { retried = pipe.gateway.cancelPrompt(directory, prompt.id) }
        runCurrent()
        val retryCancel = pipe.takeCancellation(directory, prompt.id)
        assertNotEquals(cancel.id, retryCancel.id)
        pipe.acknowledge(cancel)
        runCurrent()
        assertFalse(retry.isCompleted)
        assertEquals(PiSessionEvent.Ready(stopping), observer.latest)

        val finished = stopping.copy(isBusy = false, prompt = PiPromptState.Finished(prompt.id))
        pipe.session(prompt, finished)
        pipe.acknowledge(retryCancel)
        runCurrent()
        assertEquals(Result.Success(Unit), retried)
        assertEquals(PiSessionEvent.Ready(finished), observer.latest)
    }

    @Test
    fun cancellationWhileIdleLeavesTheSessionStateUnchanged() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val idle = PiSessionState("a")
        val observer = openObservedSession(pipe, directory, idle)

        var result: Result<Unit, String>? = null
        launch { result = pipe.gateway.cancelPrompt(directory, "previous-prompt") }
        runCurrent()
        val cancel = pipe.takeCancellation(directory, "previous-prompt")
        pipe.acknowledge(cancel)
        runCurrent()

        assertEquals(Result.Success(Unit), result)
        assertEquals(listOf(PiSessionEvent.Ready(idle)), observer.events)
    }

    @Test
    fun overlappingCancellationsCompleteByRequestId() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val observer = openObservedSession(pipe, directory, PiSessionState("a"))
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
        assertEquals(PiSessionEvent.Ready(finished), observer.latest)
    }

    @Test
    fun openSessionWithPartialFoldsAndReplacesWithoutDuplicating() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val user = text("user", "Hello")
        val initialPartial = text("assistant", "Hel")
        val updatedPartial = text("assistant", "Hello there")
        val observer = observe(pipe, directory)
        runCurrent()
        val request = pipe.takeGetState(directory)

        pipe.sessionReply(
            request,
            PiSessionState("a", messages = listOf(user), isBusy = true, prompt = PiPromptState.Running("p1")),
            partial = initialPartial,
        )
        runCurrent()
        assertEquals(
            PiSessionEvent.Ready(
                PiSessionState(
                    "a",
                    messages = listOf(user, initialPartial),
                    isBusy = true,
                    prompt = PiPromptState.Running("p1"),
                ),
            ),
            observer.latest,
        )

        pipe.streamingMessage(request, "a", updatedPartial)
        runCurrent()
        assertEquals(
            listOf(user, updatedPartial),
            (observer.latest as PiSessionEvent.Ready).session.messages,
        )
    }

    @Test
    fun hostExitFailsPendingRequestsAndPreservesPartialPromptInMessages() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val observerA = openObservedSession(pipe, directory, PiSessionState("a"))
        var result: Result<String, String>? = null
        val prompting = launch { result = pipe.gateway.startPrompt(directory, "A") }
        runCurrent()
        val prompt = pipe.takeCommand()
        val busy = PiSessionState("a", isBusy = true, prompt = PiPromptState.Running(prompt.id))
        val streaming = text("assistant", "partial")
        pipe.session(prompt, busy)
        pipe.acknowledge(prompt)
        pipe.streamingMessage(prompt, "a", streaming)
        val observerB = observe(pipe, "/projects/b/chat")
        runCurrent()
        pipe.takeGetState("/projects/b/chat")
        pipe.incoming.close()
        runCurrent()

        val error = "Pi closed its output."
        assertTrue(prompting.isCompleted)
        assertEquals(Result.Success(prompt.id), result)
        assertEquals(
            PiSessionEvent.Disconnected(
                error = error,
                session = PiSessionState("a", messages = listOf(streaming), isBusy = false, prompt = null),
            ),
            observerA.latest,
        )
        assertEquals(PiSessionEvent.Disconnected(error = error, session = null), observerB.latest)

        val observerC = observe(pipe, "/projects/c/chat")
        runCurrent()
        assertNull(pipe.tryTakeCommand())
        assertEquals(listOf(PiSessionEvent.Disconnected(error = error, session = null)), observerC.events)
    }

    @Test
    fun decodesAllWireMessageRolesPartsAndErrors() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val observer = observe(pipe, directory)
        runCurrent()
        val request = pipe.takeGetState(directory)
        val rawReply = """
            {
              "type": "response",
              "id": "${request.id}",
              "success": true,
              "data": {
                "sessionId": "s1",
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
                  {
                    "role": "assistant",
                    "content": [{"type": "text", "text": "reply"}],
                    "errorMessage": "rate limited"
                  },
                  {
                    "role": "system",
                    "content": []
                  },
                  {
                    "role": "toolResult",
                    "toolName": "bash",
                    "content": [{"type": "text", "text": "ok"}]
                  },
                  {
                    "role": "custom",
                    "content": []
                  }
                ]
              }
            }
        """.trimIndent()
        pipe.incoming.trySend(rawReply).getOrThrow()
        runCurrent()

        val expected = PiSessionState(
            sessionId = "s1",
            messages = listOf(
                PiMessage(
                    role = PiMessageRole.User,
                    parts = listOf(
                        PiMessagePart.Text("hello"),
                        PiMessagePart.ToolCall("bash"),
                        PiMessagePart.Image,
                    ),
                    errorMessage = null,
                ),
                PiMessage(
                    role = PiMessageRole.Assistant,
                    parts = listOf(PiMessagePart.Text("reply")),
                    errorMessage = "rate limited",
                ),
                PiMessage(role = PiMessageRole.System, parts = emptyList()),
                PiMessage(
                    role = PiMessageRole.ToolResult("bash"),
                    parts = listOf(PiMessagePart.Text("ok")),
                ),
                PiMessage(role = PiMessageRole.Other, parts = emptyList()),
            ),
        )
        assertEquals(PiSessionEvent.Ready(expected), observer.latest)
    }

    @Test
    fun ignoresReadyFramesIdlessResponsesAndNonApplicableStreamingMessages() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val observer = observe(pipe, directory)
        runCurrent()
        val request = pipe.takeGetState(directory)

        pipe.incoming.trySend("""{"type":"ready"}""").getOrThrow()
        pipe.incoming.trySend("""{"type":"response","success":true}""").getOrThrow()
        pipe.streamingMessage(directory, "s1", text("assistant", "before-session"))
        runCurrent()
        assertTrue(observer.events.isEmpty())

        val idle = PiSessionState("s1", isBusy = false)
        pipe.sessionReply(request, idle)
        runCurrent()
        assertEquals(listOf(PiSessionEvent.Ready(idle)), observer.events)

        pipe.streamingMessage(directory, "s1", text("assistant", "while-idle"))
        runCurrent()
        assertEquals(listOf(PiSessionEvent.Ready(idle)), observer.events)
    }

    @Test
    fun liveSessionPushBeforeGetStateReplyIsNotOverwrittenByInitialReply() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val observer = observe(pipe, directory)
        runCurrent()
        val request = pipe.takeGetState(directory)

        val live = PiSessionState("live", messages = listOf(text("assistant", "Latest")))
        pipe.session(directory, live)
        runCurrent()
        assertTrue(observer.events.isEmpty())

        pipe.sessionReply(request, PiSessionState("stale"))
        runCurrent()
        assertEquals(listOf(PiSessionEvent.Ready(live)), observer.events)
    }

    @Test
    fun hostDisconnectDuringInitialReplyClearsActivePromptInInitialSession() = withPipe { pipe ->
        val directory = "/projects/a/chat"
        val observer = observe(pipe, directory)
        runCurrent()
        val request = pipe.takeGetState(directory)

        val busy = PiSessionState(
            "s1",
            messages = listOf(text("user", "Hi")),
            isBusy = true,
            prompt = PiPromptState.Running("p1"),
        )
        pipe.sessionReply(request, busy)
        pipe.incoming.close()
        runCurrent()

        assertEquals(
            PiSessionEvent.Disconnected(
                error = "Pi closed its output.",
                session = PiSessionState("s1", messages = listOf(text("user", "Hi")), isBusy = false, prompt = null),
            ),
            observer.latest,
        )

        observer.job.cancelAndJoin()
        runCurrent()
        assertNull(pipe.tryTakeCommand())
    }

    @Test
    fun cancellingObserverAfterStartupFailureDoesNotSendCloseSession() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val dispatchers = mockk<AppDispatchers> { every { this@mockk.io } returns io }
        val incoming = Channel<String>(Channel.UNLIMITED)
        val commands = mutableListOf<String>()
        val process = mockk<PiHostProcess> {
            coEvery { awaitReady() } returns Result.Failure("Host unavailable.")
            coEvery { readLine() } coAnswers {
                val line = incoming.receiveCatching().getOrNull()
                if (line == null) Result.Failure("Pi closed its output.") else Result.Success(line)
            }
            coEvery { writeLine(any()) } coAnswers {
                commands += firstArg<String>()
                Result.Success(Unit)
            }
        }
        val gateway = PiGateway(process, dispatchers)
        val events = mutableListOf<PiSessionEvent>()
        val observer = backgroundScope.launch {
            gateway.observeSession("/projects/a/chat").collect { events += it }
        }
        try {
            runCurrent()
            assertEquals(listOf(PiSessionEvent.OpenFailed("Host unavailable.")), events)

            observer.cancelAndJoin()
            runCurrent()
            assertTrue(commands.isEmpty())
        } finally {
            incoming.close()
            runCurrent()
        }
    }

    private fun TestScope.observe(pipe: Pipe, directory: String): Observation {
        val events = mutableListOf<PiSessionEvent>()
        val job = backgroundScope.launch {
            pipe.gateway.observeSession(directory).collect { events += it }
        }
        return Observation(events, job)
    }

    private fun TestScope.openObservedSession(
        pipe: Pipe,
        directory: String,
        state: PiSessionState,
    ): Observation {
        val observer = observe(pipe, directory)
        runCurrent()
        pipe.sessionReply(pipe.takeGetState(directory), state)
        runCurrent()
        assertEquals(PiSessionEvent.Ready(state), observer.latest)
        return observer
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

    private class Observation(
        val events: MutableList<PiSessionEvent>,
        val job: Job,
    ) {
        val latest: PiSessionEvent? get() = events.lastOrNull()
    }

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

        fun sessionReply(command: Command, sessionId: String) = sessionReply(command, PiSessionState(sessionId))

        fun sessionReply(command: Command, state: PiSessionState, partial: PiMessage? = null) =
            send(Frame("response", id = command.id, success = true, data = wireSession(state, partial)))

        fun session(command: Command, state: PiSessionState, partial: PiMessage? = null) =
            session(command.cwd, state, partial)

        fun session(directory: String, state: PiSessionState, partial: PiMessage? = null) =
            send(Frame("session", cwd = directory, data = wireSession(state, partial)))

        fun streamingMessage(command: Command, sessionId: String, message: PiMessage) =
            streamingMessage(command.cwd, sessionId, message)

        fun streamingMessage(directory: String, sessionId: String, message: PiMessage) =
            send(Frame<Unit>("message", cwd = directory, sessionId = sessionId, message = wireMessage(message)))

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
