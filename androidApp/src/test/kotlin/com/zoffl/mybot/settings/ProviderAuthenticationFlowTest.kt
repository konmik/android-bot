package com.zoffl.mybot.settings

import com.zoffl.mybot.fixtures.mockDispatchers
import com.zoffl.mybot.gateway.settings.AuthInputKind
import com.zoffl.mybot.gateway.settings.AuthOption
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ProviderAuthUpdate
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.settings.PreparedAuthAnswer
import com.zoffl.mybot.stateful.settings.ProviderAuthEvent
import com.zoffl.mybot.stateful.settings.ProviderAuthState
import com.zoffl.mybot.stateful.settings.ProviderAuthentication
import com.zoffl.mybot.stateful.settings.ProviderCoordinatorState
import com.zoffl.mybot.stateful.settings.ProviderSessionCoordinator
import com.zoffl.mybot.util.Result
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
        val authEvents = MutableSharedFlow<ProviderAuthEvent>(extraBufferCapacity = 32)
        val prompt = AuthPrompt.Input(AuthInputKind.Secret, "API key")
        var discardedDraft: String? = null
        val coordinator = mockk<ProviderSessionCoordinator> {
            every { state } returns coordState
            every { this@mockk.authEvents } returns authEvents
            coEvery { login(any(), any(), any(), any()) } coAnswers {
                authEvents.emit(ProviderAuthEvent(arg(3), ProviderAuthUpdate.Prompt("p1", prompt)))
                awaitCancellation()
            }
            coEvery { discardProvider(any()) } coAnswers {
                discardedDraft = firstArg()
                Result.Success(ProviderCatalog())
            }
        }
        val authentication = ProviderAuthentication(coordinator, mockDispatchers(dispatcher))
        try {
            assertEquals(prompt, authentication.previewPrompt("added", "api_key").assertSuccess())
            assertTrue(!discardedDraft.isNullOrBlank())
            coVerify(exactly = 1) { coordinator.discardProvider(any()) }
        } finally {
            coordState.value = ProviderCoordinatorState.Closed
            runCurrent()
        }
    }

    @Test
    fun preparedAnswerAutoSubmitsMatchingPromptAndLeavesNextPromptForTheCaller() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val coordState = MutableStateFlow<ProviderCoordinatorState>(ProviderCoordinatorState.Active(connected = true))
        val authEvents = MutableSharedFlow<ProviderAuthEvent>(extraBufferCapacity = 32)
        val preview = AuthPrompt.Input(AuthInputKind.Secret, "Access token")
        val next = AuthPrompt.Select("Choose account", options = listOf(AuthOption("acct", "Account")))
        val answers = Channel<String>(Channel.UNLIMITED)
        val coordinator = mockk<ProviderSessionCoordinator> {
            every { state } returns coordState
            every { this@mockk.authEvents } returns authEvents
            every { answerAuthentication(any(), any(), any()) } answers {
                answers.trySend(firstArg())
                Result.Success(Unit)
            }
            coEvery { login(any(), any(), any(), any()) } coAnswers {
                val token = arg<String>(3)
                authEvents.emit(ProviderAuthEvent(token, ProviderAuthUpdate.Prompt("p1", preview)))
                assertEquals("secret-value", answers.receive())
                authEvents.emit(ProviderAuthEvent(token, ProviderAuthUpdate.Prompt("p2", next)))
                assertEquals("acct", answers.receive())
                Result.Success(ProviderCatalog(connectedDraftId = "draft"))
            }
        }
        val authentication = ProviderAuthentication(coordinator, mockDispatchers(dispatcher))
        try {
            val signingIn = async(start = CoroutineStart.UNDISPATCHED) {
                authentication.signIn("added", "api_key", "draft", PreparedAuthAnswer(preview, "secret-value"))
            }
            runCurrent()
            assertEquals(next, (authentication.state.value as ProviderAuthState.Active).activePrompt?.prompt)
            authentication.choose("missing").assertSuccess()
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
        val authEvents = MutableSharedFlow<ProviderAuthEvent>(extraBufferCapacity = 32)
        val preview = AuthPrompt.Input(AuthInputKind.Secret, "Access token")
        val changed = AuthPrompt.Input(AuthInputKind.Secret, "Different prompt")
        val answered = CompletableDeferred<String>()
        val coordinator = mockk<ProviderSessionCoordinator> {
            every { state } returns coordState
            every { this@mockk.authEvents } returns authEvents
            every { answerAuthentication(any(), any(), any()) } answers {
                answered.complete(firstArg())
                Result.Success(Unit)
            }
            coEvery { login(any(), any(), any(), any()) } coAnswers {
                authEvents.emit(ProviderAuthEvent(arg(3), ProviderAuthUpdate.Prompt("p1", changed)))
                answered.await()
                Result.Failure("Rejected")
            }
        }
        val authentication = ProviderAuthentication(coordinator, mockDispatchers(dispatcher))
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
}
