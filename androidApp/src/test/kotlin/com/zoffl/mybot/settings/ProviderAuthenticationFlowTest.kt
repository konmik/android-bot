package com.zoffl.mybot.settings

import com.zoffl.mybot.gateway.settings.AuthOption
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ProviderAuthUpdate
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderGateway
import com.zoffl.mybot.gateway.settings.ProviderGatewayEvent
import com.zoffl.mybot.gateway.settings.ProviderGatewayReply
import com.zoffl.mybot.gateway.settings.ProviderOperation
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.settings.PreparedAuthAnswer
import com.zoffl.mybot.stateful.settings.ProviderAuthentication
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
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderAuthenticationFlowTest {
    @Test
    fun previewPromptCapturesFirstPromptAndDiscardsItsPreviewDraft() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = MutableSharedFlow<ProviderGatewayEvent>(extraBufferCapacity = 32)
        val prompt = AuthPrompt("preview-1", "secret", "API key")
        var discardedDraft: String? = null
        val gateway = mockk<ProviderGateway> {
            every { this@mockk.events } returns events
            coEvery { execute(any(), any(), any()) } coAnswers {
                when (val op = firstArg<ProviderOperation>()) {
                    is ProviderOperation.Login -> {
                        val requestId = thirdArg<String?>()!!
                        events.emit(ProviderGatewayEvent.LoginStarted(requestId, 1L))
                        events.emit(ProviderGatewayEvent.Authentication(requestId, ProviderAuthUpdate.Prompt(prompt), 2L))
                        awaitCancellation()
                    }
                    is ProviderOperation.DiscardProvider -> {
                        discardedDraft = op.draftId
                        Result.Success(ProviderGatewayReply("source", ProviderContext(), ProviderCatalog(), stale = false))
                    }
                    else -> error("Unexpected operation $op")
                }
            }
        }
        val authentication = ProviderAuthentication(gateway, dispatcher)
        try {
            assertEquals(prompt, authentication.previewPrompt("added", "api_key").assertSuccess())
            assertTrue(!discardedDraft.isNullOrBlank())
            coVerify(exactly = 1) { gateway.execute(match { it is ProviderOperation.DiscardProvider }, any(), any()) }
        } finally {
            events.emit(ProviderGatewayEvent.Work(working = false, available = false, sequence = 99L))
            runCurrent()
        }
    }

    @Test
    fun preparedAnswerAutoSubmitsMatchingPromptAndLeavesNextPromptForTheCaller() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = MutableSharedFlow<ProviderGatewayEvent>(extraBufferCapacity = 32)
        val preview = AuthPrompt("preview", "secret", "Access token")
        val next = AuthPrompt("select-1", "select", "Choose account", options = listOf(AuthOption("acct", "Account")))
        val answers = Channel<Pair<String, String>>(Channel.UNLIMITED)
        val gateway = mockk<ProviderGateway> {
            every { this@mockk.events } returns events
            every { answerAuthentication(any(), any()) } answers {
                answers.trySend(firstArg<String>() to secondArg<String>())
                Result.Success(Unit)
            }
            coEvery { execute(any(), any(), any()) } coAnswers {
                val requestId = thirdArg<String?>()!!
                events.emit(ProviderGatewayEvent.LoginStarted(requestId, 1L))
                events.emit(ProviderGatewayEvent.Authentication(requestId, ProviderAuthUpdate.Prompt(preview.copy(id = "live-1")), 2L))
                assertEquals("live-1" to "secret-value", answers.receive())
                events.emit(ProviderGatewayEvent.Authentication(requestId, ProviderAuthUpdate.Prompt(next), 3L))
                assertEquals("select-1" to "acct", answers.receive())
                Result.Success(ProviderGatewayReply("source", ProviderContext(), ProviderCatalog(connectedDraftId = "draft"), stale = false))
            }
        }
        val authentication = ProviderAuthentication(gateway, dispatcher)
        try {
            val signingIn = async(start = CoroutineStart.UNDISPATCHED) {
                authentication.signIn("added", "api_key", "draft", PreparedAuthAnswer(preview, "secret-value"))
            }
            runCurrent()
            assertEquals(next, authentication.state.value.prompt)
            authentication.choose("select-1", "missing").assertSuccess()
            assertFalse(signingIn.isCompleted)
            authentication.choose("select-1", "acct").assertSuccess()
            signingIn.await().assertSuccess()
            assertNull(authentication.state.value.prompt)
        } finally {
            events.emit(ProviderGatewayEvent.Work(working = false, available = false, sequence = 99L))
            runCurrent()
        }
    }

    @Test
    fun mismatchedLivePromptDoesNotConsumePreparedAnswer() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = MutableSharedFlow<ProviderGatewayEvent>(extraBufferCapacity = 32)
        val preview = AuthPrompt("preview", "secret", "Access token")
        val changed = AuthPrompt("live-2", "secret", "Different prompt")
        val answered = CompletableDeferred<String>()
        val gateway = mockk<ProviderGateway> {
            every { this@mockk.events } returns events
            every { answerAuthentication(any(), any()) } answers {
                answered.complete(secondArg())
                Result.Success(Unit)
            }
            coEvery { execute(any(), any(), any()) } coAnswers {
                val requestId = thirdArg<String?>()!!
                events.emit(ProviderGatewayEvent.LoginStarted(requestId, 1L))
                events.emit(ProviderGatewayEvent.Authentication(requestId, ProviderAuthUpdate.Prompt(changed), 2L))
                answered.await()
                Result.Failure("Rejected")
            }
        }
        val authentication = ProviderAuthentication(gateway, dispatcher)
        try {
            val signingIn = async(start = CoroutineStart.UNDISPATCHED) {
                authentication.signIn("added", "api_key", "draft", PreparedAuthAnswer(preview, "stale-value"))
            }
            runCurrent()
            assertFalse(answered.isCompleted)
            assertEquals(changed, authentication.state.value.prompt)
            authentication.respond("live-2", "fresh-value").assertSuccess()
            assertEquals("fresh-value", answered.await())
            assertEquals("Rejected", signingIn.await().assertFailure())
        } finally {
            events.emit(ProviderGatewayEvent.Work(working = false, available = false, sequence = 99L))
            runCurrent()
        }
    }
}
