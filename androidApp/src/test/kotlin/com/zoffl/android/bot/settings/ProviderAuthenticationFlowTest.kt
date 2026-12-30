package com.zoffl.android.bot.settings

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthOption
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.ProviderAuthUpdate
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderHostEvent
import com.zoffl.android.bot.gateway.settings.ProviderHostGateway
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.settings.PreparedAuthAnswer
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.stateful.settings.ProviderAuthentication
import com.zoffl.android.bot.stateful.settings.ProviderCoordinatorState
import com.zoffl.android.bot.stateful.settings.ProviderSessionCoordinator
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderAuthenticationFlowTest {
    @Test
    fun previewPromptCapturesFirstPromptAndDiscardsItsPreviewDraft() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val coordState = MutableStateFlow<ProviderCoordinatorState>(ProviderCoordinatorState.Active(connected = true))
        val hostEvents = MutableSharedFlow<ProviderHostEvent>(extraBufferCapacity = 32)
        val prompt = AuthPrompt.Input(AuthInputKind.Secret, "API key")
        var discardedDraft: String? = null
        val host = mockk<ProviderHostGateway> {
            every { events } returns hostEvents
        }
        val coordinator = mockk<ProviderSessionCoordinator> {
            every { state } returns coordState
            coEvery { login(any(), any(), any(), any()) } coAnswers {
                hostEvents.emit(ProviderHostEvent.Auth(arg(3), ProviderAuthUpdate.Prompt("p1", prompt)))
                awaitCancellation()
            }
            coEvery { discardProviderIfConnected(any()) } coAnswers {
                discardedDraft = firstArg()
                Result.Success(Unit)
            }
        }
        val authentication = ProviderAuthentication(coordinator, host, mockDispatchers(dispatcher))
        try {
            assertEquals(prompt, authentication.previewPrompt("added", "api_key").assertSuccess())
            assertTrue(!discardedDraft.isNullOrBlank())
            coVerify(exactly = 1) { coordinator.discardProviderIfConnected(any()) }
        } finally {
            coordState.value = ProviderCoordinatorState.Closed
            runCurrent()
        }
    }

    @Test
    fun previewPromptReturnsFailureWhenCoordinatorClosesWhileWaiting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val coordState = MutableStateFlow<ProviderCoordinatorState>(ProviderCoordinatorState.Active(connected = true))
        val hostEvents = MutableSharedFlow<ProviderHostEvent>(extraBufferCapacity = 32)
        val host = mockk<ProviderHostGateway> {
            every { events } returns hostEvents
        }
        val coordinator = mockk<ProviderSessionCoordinator> {
            every { state } returns coordState
            coEvery { login(any(), any(), any(), any()) } coAnswers { awaitCancellation() }
            coEvery { discardProviderIfConnected(any()) } throws IllegalStateException("cleanup error")
        }
        val authentication = ProviderAuthentication(coordinator, host, mockDispatchers(dispatcher))
        val preview = async(start = CoroutineStart.UNDISPATCHED) {
            authentication.previewPrompt("added", "api_key")
        }
        runCurrent()
        coordState.value = ProviderCoordinatorState.Closed
        runCurrent()
        assertEquals(UiText.Literal("Provider settings are closed."), preview.await().assertFailure())
    }

    @Test
    fun preparedAnswerAutoSubmitsMatchingPromptAndLeavesNextPromptForTheCaller() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val coordState = MutableStateFlow<ProviderCoordinatorState>(ProviderCoordinatorState.Active(connected = true))
        val hostEvents = MutableSharedFlow<ProviderHostEvent>(extraBufferCapacity = 32)
        val preview = AuthPrompt.Input(AuthInputKind.Secret, "Access token")
        val next = AuthPrompt.Select("Choose account", options = listOf(AuthOption("acct", "Account")))
        val answers = Channel<String>(Channel.UNLIMITED)
        val host = mockk<ProviderHostGateway> {
            every { events } returns hostEvents
            every { answerAuthentication(any(), any(), any()) } answers {
                check(answers.trySend(firstArg()).isSuccess)
                Result.Success(Unit)
            }
        }
        val coordinator = mockk<ProviderSessionCoordinator> {
            every { state } returns coordState
            coEvery { login(any(), any(), any(), any()) } coAnswers {
                val token = arg<String>(3)
                hostEvents.emit(ProviderHostEvent.Auth(token, ProviderAuthUpdate.Prompt("p1", preview)))
                assertEquals("secret-value", answers.receive())
                hostEvents.emit(ProviderHostEvent.Auth(token, ProviderAuthUpdate.Prompt("p2", next)))
                assertEquals("acct", answers.receive())
                Result.Success(ProviderCatalog(connectedDraftId = "draft"))
            }
        }
        val authentication = ProviderAuthentication(coordinator, host, mockDispatchers(dispatcher))
        try {
            val signingIn = async(start = CoroutineStart.UNDISPATCHED) {
                authentication.signIn("added", "api_key", "draft", PreparedAuthAnswer(preview, "secret-value"))
            }
            runCurrent()
            assertEquals(next, (authentication.state.value as ProviderAuthState.Active).activePrompt?.prompt)
            authentication.choose("missing").assertFailure()
            assertFalse(signingIn.isCompleted)
            authentication.choose("acct").assertSuccess()
            signingIn.await().assertSuccess()
            assertEquals(ProviderAuthState.Idle, authentication.state.value)
        } finally {
            coordState.value = ProviderCoordinatorState.Closed
            runCurrent()
        }
    }

    @Test
    fun mismatchedLivePromptDoesNotConsumePreparedAnswer() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val coordState = MutableStateFlow<ProviderCoordinatorState>(ProviderCoordinatorState.Active(connected = true))
        val hostEvents = MutableSharedFlow<ProviderHostEvent>(extraBufferCapacity = 32)
        val preview = AuthPrompt.Input(AuthInputKind.Secret, "Access token")
        val changed = AuthPrompt.Input(AuthInputKind.Secret, "Different prompt")
        val answered = CompletableDeferred<String>()
        val host = mockk<ProviderHostGateway> {
            every { events } returns hostEvents
            every { answerAuthentication(any(), any(), any()) } answers {
                answered.complete(firstArg())
                Result.Success(Unit)
            }
        }
        val coordinator = mockk<ProviderSessionCoordinator> {
            every { state } returns coordState
            coEvery { login(any(), any(), any(), any()) } coAnswers {
                hostEvents.emit(ProviderHostEvent.Auth(arg(3), ProviderAuthUpdate.Prompt("p1", changed)))
                answered.await()
                Result.Failure("Rejected")
            }
        }
        val authentication = ProviderAuthentication(coordinator, host, mockDispatchers(dispatcher))
        try {
            val signingIn = async(start = CoroutineStart.UNDISPATCHED) {
                authentication.signIn("added", "api_key", "draft", PreparedAuthAnswer(preview, "stale-value"))
            }
            runCurrent()
            assertFalse(answered.isCompleted)
            assertEquals(changed, (authentication.state.value as ProviderAuthState.Active).activePrompt?.prompt)
            authentication.respond("fresh-value").assertSuccess()
            assertEquals("fresh-value", answered.await())
            assertEquals("Rejected", signingIn.await().assertFailure())
        } finally {
            coordState.value = ProviderCoordinatorState.Closed
            runCurrent()
        }
    }

    @Test
    fun exceptionDuringAnswerDeliveryClearsSubmittingStateForRetry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val coordState = MutableStateFlow<ProviderCoordinatorState>(ProviderCoordinatorState.Active(connected = true))
        val hostEvents = MutableSharedFlow<ProviderHostEvent>(extraBufferCapacity = 32)
        val prompt = AuthPrompt.Input(AuthInputKind.Secret, "API key")
        val loginGate = CompletableDeferred<Result<ProviderCatalog, String>>()
        var failOnce = true
        val host = mockk<ProviderHostGateway> {
            every { events } returns hostEvents
            every { answerAuthentication(any(), any(), any()) } answers {
                if (failOnce) {
                    failOnce = false
                    throw IllegalStateException("Transport crashed")
                }
                Result.Success(Unit)
            }
        }
        val coordinator = mockk<ProviderSessionCoordinator> {
            every { state } returns coordState
            coEvery { login(any(), any(), any(), any()) } coAnswers { loginGate.await() }
        }
        val authentication = ProviderAuthentication(coordinator, host, mockDispatchers(dispatcher))
        try {
            val signingIn = async(start = CoroutineStart.UNDISPATCHED) {
                authentication.signIn("added", "api_key", sessionToken = "t1")
            }
            hostEvents.tryEmit(ProviderHostEvent.Auth("t1", ProviderAuthUpdate.Prompt("p1", prompt)))
            runCurrent()
            assertEquals("Transport crashed", authentication.respond("secret").assertFailure())
            val active = authentication.state.value as ProviderAuthState.Active
            assertEquals("Transport crashed", active.activePrompt?.error)
            authentication.respond("secret").assertSuccess()
            loginGate.complete(Result.Success(ProviderCatalog()))
            signingIn.await().assertSuccess()
        } finally {
            coordState.value = ProviderCoordinatorState.Closed
            runCurrent()
        }
    }
}
