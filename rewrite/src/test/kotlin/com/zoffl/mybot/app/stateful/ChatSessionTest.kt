package com.zoffl.mybot.app.stateful

import com.zoffl.mybot.app.gateway.pi.PiGateway
import com.zoffl.mybot.app.gateway.pi.PiMessage
import com.zoffl.mybot.app.gateway.pi.PiMessagePart
import com.zoffl.mybot.app.gateway.pi.PiMessageRole
import com.zoffl.mybot.app.gateway.pi.PiPromptState
import com.zoffl.mybot.app.gateway.pi.PiSessionEvent
import com.zoffl.mybot.app.gateway.pi.PiSessionState
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatSessionTest {
    private val directory = "/projects/example"

    @Test
    fun reusesSessionWhileCollectorsAreActiveAndWithinIdleTimeout() = runTest {
        val env = environment(this)
        env.events.value = PiSessionEvent.Ready(PiSessionState())

        val first = env.repository.getOrCreate("example")
        val firstCollector = collectState(first)
        runCurrent()
        assertEquals(1, env.metrics.openCount)
        assertEquals(1, env.metrics.activeObservers)
        assertEquals(ChatSessionState.Ready(PiSessionState()), first.state.value)

        firstCollector.cancelAndJoin()
        runCurrent()
        advanceTimeBy(59_000)
        runCurrent()
        assertEquals(1, env.metrics.openCount)
        assertEquals(1, env.metrics.activeObservers)
        assertEquals(ChatSessionState.Ready(PiSessionState()), first.state.value)

        val second = env.repository.getOrCreate("example")
        assertSame(first, second)
        val secondCollector = collectState(second)
        runCurrent()
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(1, env.metrics.openCount)
        assertEquals(1, env.metrics.activeObservers)
        assertEquals(ChatSessionState.Ready(PiSessionState()), second.state.value)
        secondCollector.cancelAndJoin()
    }

    @Test
    fun shutsDownSessionAfterOneMinuteWithZeroCollectorsAndRemovesFromRepository() = runTest {
        val env = environment(this)
        val firstMessage = PiMessage(PiMessageRole.Assistant, listOf(PiMessagePart.Text("First")))
        env.events.value = PiSessionEvent.Ready(PiSessionState(messages = listOf(firstMessage)))
        val first = env.repository.getOrCreate("example")

        val firstCollector = collectState(first)
        runCurrent()
        assertEquals(1, env.metrics.openCount)
        assertEquals(1, env.metrics.activeObservers)
        assertEquals(ChatSessionState.Ready(PiSessionState(messages = listOf(firstMessage))), first.state.value)

        firstCollector.cancelAndJoin()
        runCurrent()
        advanceTimeBy(59_999)
        runCurrent()
        assertEquals(1, env.metrics.activeObservers)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(0, env.metrics.activeObservers)

        val secondMessage = PiMessage(PiMessageRole.Assistant, listOf(PiMessagePart.Text("Second")))
        env.events.value = PiSessionEvent.Ready(PiSessionState(messages = listOf(secondMessage)))
        val second = env.repository.getOrCreate("example")
        assertNotSame(first, second)
        assertEquals(ChatSessionState.Loading, second.state.value)
        val secondCollector = collectState(second)
        runCurrent()
        assertEquals(2, env.metrics.openCount)
        assertEquals(1, env.metrics.activeObservers)
        assertEquals(ChatSessionState.Ready(PiSessionState(messages = listOf(secondMessage))), second.state.value)
        secondCollector.cancelAndJoin()
    }

    @Test
    fun multipleConcurrentCollectorsKeepSessionAliveUntilOneMinuteAfterLastLeaves() = runTest {
        val env = environment(this)
        env.events.value = PiSessionEvent.Ready(PiSessionState())

        val first = env.repository.getOrCreate("example")
        val second = env.repository.getOrCreate("example")
        assertSame(first, second)

        val collectorA = collectState(first)
        val collectorB = collectState(second)
        runCurrent()
        assertEquals(1, env.metrics.openCount)
        assertEquals(1, env.metrics.activeObservers)

        collectorA.cancelAndJoin()
        runCurrent()
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(1, env.metrics.activeObservers)

        collectorB.cancelAndJoin()
        runCurrent()
        advanceTimeBy(59_000)
        runCurrent()
        assertEquals(1, env.metrics.activeObservers)

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(0, env.metrics.activeObservers)
    }

    @Test
    fun leavingWhilePromptIsBusyKeepsSessionAliveUntilOneMinuteAfterFinished() = runTest {
        val env = environment(this)
        val idle = PiSessionState()
        val busy = idle.copy(isBusy = true, prompt = PiPromptState.Running)
        val stopping = idle.copy(isBusy = true, prompt = PiPromptState.Stopping)
        val finished = idle.copy(isBusy = false, prompt = PiPromptState.Finished())
        env.events.value = PiSessionEvent.Ready(idle)
        coEvery { env.gateway.startPrompt(directory, "Hello") } coAnswers {
            env.events.value = PiSessionEvent.Ready(busy)
            Result.Success(Unit)
        }
        val session = env.repository.getOrCreate("example")
        val uiObserver = collectState(session)
        runCurrent()

        assertEquals(Result.Success(Unit), session.submitPrompt("Hello"))
        runCurrent()
        assertEquals(ChatSessionState.Ready(busy), session.state.value)
        assertEquals(1, env.metrics.activeObservers)

        uiObserver.cancelAndJoin()
        runCurrent()
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(1, env.metrics.activeObservers)
        assertEquals(ChatSessionState.Ready(busy), session.state.value)

        env.events.value = PiSessionEvent.Ready(stopping)
        runCurrent()
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(1, env.metrics.activeObservers)
        assertEquals(ChatSessionState.Ready(stopping), session.state.value)

        env.events.value = PiSessionEvent.Ready(finished)
        runCurrent()
        assertEquals(1, env.metrics.activeObservers)
        assertEquals(ChatSessionState.Ready(finished, completedPrompts = 1), session.state.value)

        advanceTimeBy(59_000)
        runCurrent()
        assertEquals(1, env.metrics.activeObservers)

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(0, env.metrics.activeObservers)
    }

    @Test
    fun projectsReadyOpenFailedAndDisconnectedEvents() = runTest {
        val env = environment(this)
        val session = env.repository.getOrCreate("example")
        val collector = collectState(session)
        runCurrent()
        assertEquals(ChatSessionState.Loading, session.state.value)

        val opened = PiSessionState()
        env.events.value = PiSessionEvent.Ready(opened)
        runCurrent()
        assertEquals(ChatSessionState.Ready(opened), session.state.value)

        env.events.value = PiSessionEvent.OpenFailed("Opening failed")
        runCurrent()
        assertEquals(ChatSessionState.OpenFailed("Opening failed"), session.state.value)

        env.events.value = PiSessionEvent.Disconnected("Host crashed", opened)
        runCurrent()
        assertEquals(ChatSessionState.Disconnected("Host crashed", opened), session.state.value)
        collector.cancelAndJoin()
    }

    @Test
    fun submitPromptDoesNotOverwriteOpenFailed() = runTest {
        val env = environment(this)
        env.events.value = PiSessionEvent.OpenFailed("Opening failed")
        val session = env.repository.getOrCreate("example")
        val collector = collectState(session)
        runCurrent()

        assertEquals(Result.Failure("Enter a message."), session.submitPrompt("   "))
        runCurrent()
        assertEquals(ChatSessionState.OpenFailed("Opening failed"), session.state.value)
        collector.cancelAndJoin()
    }

    @Test
    fun submitPromptPublishesBlankAndRpcFailuresAndClearsOnRunningPrompt() = runTest {
        val env = environment(this)
        val initial = PiSessionState()
        env.events.value = PiSessionEvent.Ready(initial)
        val session = env.repository.getOrCreate("example")
        val collector = collectState(session)
        runCurrent()

        assertEquals(Result.Failure("Enter a message."), session.submitPrompt("   "))
        runCurrent()
        assertEquals("Enter a message.", (session.state.value as ChatSessionState.Ready).commandError)

        coEvery { env.gateway.startPrompt(directory, "Hello") } returns Result.Failure("Send failed")
        assertEquals(Result.Failure("Send failed"), session.submitPrompt("Hello"))
        runCurrent()
        assertEquals("Send failed", (session.state.value as ChatSessionState.Ready).commandError)

        val message = PiMessage(PiMessageRole.Assistant, listOf(PiMessagePart.Text("Earlier")))
        env.events.value = PiSessionEvent.Ready(initial.copy(messages = listOf(message)))
        runCurrent()
        assertEquals("Send failed", (session.state.value as ChatSessionState.Ready).commandError)

        coEvery { env.gateway.startPrompt(directory, "Hello") } coAnswers {
            env.events.value = PiSessionEvent.Ready(initial.copy(isBusy = true, prompt = PiPromptState.Running))
            Result.Success(Unit)
        }
        assertEquals(Result.Success(Unit), session.submitPrompt("Hello"))
        runCurrent()
        assertNull((session.state.value as ChatSessionState.Ready).commandError)

        env.events.value = PiSessionEvent.Ready(initial.copy(isBusy = false, prompt = PiPromptState.Finished()))
        runCurrent()
        coEvery { env.gateway.startPrompt(directory, "Again") } returns Result.Failure("Send failed")
        assertEquals(Result.Failure("Send failed"), session.submitPrompt("Again"))
        runCurrent()
        assertEquals("Send failed", (session.state.value as ChatSessionState.Ready).commandError)

        env.events.value = PiSessionEvent.Ready(initial.copy(isBusy = false, prompt = PiPromptState.Finished("Model failed")))
        runCurrent()
        assertNull((session.state.value as ChatSessionState.Ready).commandError)
        collector.cancelAndJoin()
    }

    @Test
    fun submitPromptSurvivesCallerCancellationAndTimesOutInOwnerScope() = runTest {
        val env = environment(this)
        val release = MutableStateFlow(false)
        env.events.value = PiSessionEvent.Ready(PiSessionState())
        coEvery { env.gateway.startPrompt(directory, "Hello") } coAnswers {
            release.first { it }
            Result.Failure("Send failed")
        }
        val session = env.repository.getOrCreate("example")
        val collector = collectState(session)
        runCurrent()

        val caller = launch { session.submitPrompt("Hello") }
        runCurrent()
        caller.cancelAndJoin()

        release.value = true
        runCurrent()
        assertEquals("Send failed", (session.state.value as ChatSessionState.Ready).commandError)

        val never = MutableStateFlow(false)
        coEvery { env.gateway.startPrompt(directory, "Stall") } coAnswers {
            never.first { it }
            Result.Success(Unit)
        }
        var timeoutResult: Result<Unit, String>? = null
        val stalled = launch { timeoutResult = session.submitPrompt("Stall") }
        runCurrent()
        advanceTimeBy(16_000)
        stalled.join()
        runCurrent()
        assertEquals(Result.Failure("Pi did not reply in time."), timeoutResult)
        assertEquals("Pi did not reply in time.", (session.state.value as ChatSessionState.Ready).commandError)
        collector.cancelAndJoin()
    }

    @Test
    fun stopPromptPublishesErrorRejectsLateFailureWhenStoppingAndSurvivesCancellation() = runTest {
        val env = environment(this)
        val release = MutableStateFlow(false)
        val running = PiSessionState(isBusy = true, prompt = PiPromptState.Running)
        env.events.value = PiSessionEvent.Ready(running)
        coEvery { env.gateway.cancelPrompt(directory) } returns Result.Failure("Stop failed")
        val session = env.repository.getOrCreate("example")
        val collector = collectState(session)
        runCurrent()

        assertEquals(Result.Failure("Stop failed"), session.stopPrompt())
        runCurrent()
        assertEquals("Stop failed", (session.state.value as ChatSessionState.Ready).commandError)

        coEvery { env.gateway.cancelPrompt(directory) } coAnswers {
            release.first { it }
            Result.Failure("Late stop failed")
        }
        val caller = launch { session.stopPrompt() }
        runCurrent()
        caller.cancelAndJoin()
        env.events.value = PiSessionEvent.Ready(running.copy(prompt = PiPromptState.Stopping))
        runCurrent()
        release.value = true
        runCurrent()
        assertNull((session.state.value as ChatSessionState.Ready).commandError)
        collector.cancelAndJoin()
    }

    @Test
    fun commandsCaptureThrownGatewayExceptionsAndIgnoreStateUpdateWhenNotReady() = runTest {
        val env = environment(this)
        env.events.value = PiSessionEvent.OpenFailed("Opening failed")
        coEvery { env.gateway.startPrompt(directory, "Hello") } throws IllegalStateException("Host broken")
        val session = env.repository.getOrCreate("example")
        val collector = collectState(session)
        runCurrent()

        assertEquals(Result.Failure("Host broken"), session.submitPrompt("Hello"))
        runCurrent()
        assertEquals(ChatSessionState.OpenFailed("Opening failed"), session.state.value)

        env.events.value = PiSessionEvent.Ready(PiSessionState())
        runCurrent()
        coEvery { env.gateway.startPrompt(directory, "Fallback") } throws IllegalStateException()
        assertEquals(Result.Failure("Could not send the message."), session.submitPrompt("Fallback"))
        runCurrent()
        assertEquals("Could not send the message.", (session.state.value as ChatSessionState.Ready).commandError)
        collector.cancelAndJoin()
    }

    @Test
    fun keepAliveWaitsPastPrePromptSnapshotAndReleasesOnDisconnectOrOpenFailed() = runTest {
        val env = environment(this)
        val idle = PiSessionState()
        val busy = idle.copy(isBusy = true, prompt = PiPromptState.Running)
        env.events.value = PiSessionEvent.Ready(idle)
        coEvery { env.gateway.startPrompt(directory, "Deferred") } returns Result.Success(Unit)
        val session = env.repository.getOrCreate("example")
        val uiObserver = collectState(session)
        runCurrent()

        assertEquals(Result.Success(Unit), session.submitPrompt("Deferred"))
        runCurrent()
        uiObserver.cancelAndJoin()
        runCurrent()
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(1, env.metrics.activeObservers)

        env.events.value = PiSessionEvent.Ready(busy)
        runCurrent()
        env.events.value = PiSessionEvent.Disconnected("Lost host", busy)
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(0, env.metrics.activeObservers)

        val secondIdle = PiSessionState()
        env.events.value = PiSessionEvent.Ready(secondIdle)
        coEvery { env.gateway.startPrompt(directory, "FailOpen") } coAnswers {
            env.events.value = PiSessionEvent.Ready(secondIdle.copy(isBusy = true, prompt = PiPromptState.Running))
            Result.Success(Unit)
        }
        val second = env.repository.getOrCreate("example")
        val secondObserver = collectState(second)
        runCurrent()
        assertEquals(Result.Success(Unit), second.submitPrompt("FailOpen"))
        runCurrent()
        secondObserver.cancelAndJoin()
        runCurrent()
        env.events.value = PiSessionEvent.OpenFailed("Session closed")
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(0, env.metrics.activeObservers)

        env.events.value = null
        coEvery { env.gateway.startPrompt(directory, "Early") } returns Result.Success(Unit)
        val loadingSession = env.repository.getOrCreate("example")
        assertEquals(ChatSessionState.Loading, loadingSession.state.value)
        assertEquals(Result.Success(Unit), loadingSession.submitPrompt("Early"))
        runCurrent()
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(1, env.metrics.activeObservers)

        env.events.value = PiSessionEvent.Ready(PiSessionState())
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(0, env.metrics.activeObservers)
    }

    private fun TestScope.collectState(session: ChatSession): Job =
        backgroundScope.launch { session.state.collect {} }

    private fun environment(scope: TestScope): Environment {
        val events = MutableStateFlow<PiSessionEvent?>(null)
        val gateway = mockk<PiGateway>()
        val io = StandardTestDispatcher(scope.testScheduler)
        val dispatchers = mockk<AppDispatchers>()
        val metrics = ObserverMetrics()
        every { dispatchers.io } returns io
        every { gateway.observeSession(directory) } returns events
            .filterNotNull()
            .onStart {
                metrics.openCount += 1
                metrics.activeObservers += 1
            }
            .onCompletion {
                metrics.activeObservers -= 1
            }
        return Environment(
            events = events,
            gateway = gateway,
            metrics = metrics,
            repository = ChatSessionRepository(gateway, dispatchers),
        )
    }

    private class ObserverMetrics(
        var openCount: Int = 0,
        var activeObservers: Int = 0,
    )

    private class Environment(
        val events: MutableStateFlow<PiSessionEvent?>,
        val gateway: PiGateway,
        val metrics: ObserverMetrics,
        val repository: ChatSessionRepository,
    )
}
