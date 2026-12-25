package com.zoffl.android.bot.settings

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.fixtures.mockPermissions
import com.zoffl.android.bot.gateway.permissions.AppPermissionState
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthOption
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.ProviderAuthLinkMode
import com.zoffl.android.bot.gateway.settings.ProviderAuthUpdate
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderContext
import com.zoffl.android.bot.gateway.settings.ProviderHostEvent
import com.zoffl.android.bot.gateway.settings.ProviderHostGateway
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.gateway.speech.SpeechEvent
import com.zoffl.android.bot.gateway.speech.SpeechGateway
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.settings.ProviderAuthEvent
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.stateful.settings.ProviderAuthentication
import com.zoffl.android.bot.stateful.settings.ProviderCoordinatorCatalog
import com.zoffl.android.bot.stateful.settings.ProviderCoordinatorState
import com.zoffl.android.bot.stateful.settings.ProviderSessionCoordinator
import com.zoffl.android.bot.stateful.speech.Dictation
import com.zoffl.android.bot.stateful.speech.DictationState
import com.zoffl.android.bot.testDeviceControl
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderCoreBranchCoverageTest {
    @Test
    fun providerAuthenticationCoversGuardsDeliveryFailureAndCloseBranches() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val coordState = MutableStateFlow<ProviderCoordinatorState>(
            ProviderCoordinatorState.Active(connected = false, working = false, content = ProviderCoordinatorCatalog.Unloaded()),
        )
        val authEvents = MutableSharedFlow<ProviderAuthEvent>(extraBufferCapacity = 16)
        val loginGate = CompletableDeferred<Result<ProviderCatalog, String>>()
        var answerResult: Result<Unit, String> = Result.Failure("Send failed")
        val coordinator = mockk<ProviderSessionCoordinator> {
            every { state } returns coordState
            every { this@mockk.authEvents } returns authEvents
            coEvery { login(any(), any(), any(), any()) } coAnswers { loginGate.await() }
            every { answerAuthentication(any(), any(), any()) } answers { answerResult }
        }
        val auth = ProviderAuthentication(coordinator, mockDispatchers(dispatcher))
        runCurrent()

        auth.respond("ignored-disconnected").assertSuccess()
        authEvents.tryEmit(ProviderAuthEvent("t1", ProviderAuthUpdate.Prompt("p0", AuthPrompt.Input(AuthInputKind.Text, "M"))))
        authEvents.tryEmit(ProviderAuthEvent("t1", ProviderAuthUpdate.PromptClosed("p0")))
        authEvents.tryEmit(ProviderAuthEvent("t1", ProviderAuthUpdate.Progress("m", "https://u", ProviderAuthLinkMode.DeviceCode, "c")))
        runCurrent()

        coordState.value = ProviderCoordinatorState.Active(connected = true, working = false, content = ProviderCoordinatorCatalog.Unloaded())
        val firstLogin = launch { auth.signIn("p", "oauth", sessionToken = "t1") }
        runCurrent()
        assertEquals("Authentication is already running.", auth.signIn("p", "oauth", sessionToken = "t2").assertFailure())

        val selectPrompt = AuthPrompt.Select("Pick", listOf(AuthOption("a", "A")))
        authEvents.tryEmit(ProviderAuthEvent("wrong", ProviderAuthUpdate.Prompt("p1", selectPrompt)))
        authEvents.tryEmit(ProviderAuthEvent("wrong", ProviderAuthUpdate.Progress("m", null, null, null)))
        authEvents.tryEmit(ProviderAuthEvent("t1", ProviderAuthUpdate.Progress("Step 1", "https://a", ProviderAuthLinkMode.DeviceCode, "CODE")))
        authEvents.tryEmit(ProviderAuthEvent("t1", ProviderAuthUpdate.Progress("Step 2", null, null, null)))
        authEvents.tryEmit(ProviderAuthEvent("t1", ProviderAuthUpdate.Prompt("p1", selectPrompt)))
        runCurrent()

        val active = assertIs<ProviderAuthState.Active>(auth.state.value)
        assertEquals("https://a", active.url)
        assertEquals("CODE", active.userCode)
        assertEquals("p1", active.activePrompt?.id)

        auth.choose("missing", "t1").assertSuccess()
        auth.choose("a", "wrong").assertSuccess()
        assertEquals("Send failed", auth.choose("a", null).assertFailure())
        runCurrent()
        assertEquals("Send failed", assertIs<ProviderAuthState.Active>(auth.state.value).activePrompt?.error)

        answerResult = Result.Success(Unit)
        auth.choose("a", "t1").assertSuccess()
        runCurrent()
        assertNull(assertIs<ProviderAuthState.Active>(auth.state.value).activePrompt)

        authEvents.tryEmit(ProviderAuthEvent("t1", ProviderAuthUpdate.Prompt("p2", AuthPrompt.Input(AuthInputKind.Text, "Code"))))
        runCurrent()
        authEvents.tryEmit(ProviderAuthEvent("t1", ProviderAuthUpdate.PromptClosed("wrong-id")))
        runCurrent()
        assertEquals("p2", assertIs<ProviderAuthState.Active>(auth.state.value).activePrompt?.id)
        authEvents.tryEmit(ProviderAuthEvent("t1", ProviderAuthUpdate.PromptClosed("p2")))
        runCurrent()
        assertNull(assertIs<ProviderAuthState.Active>(auth.state.value).activePrompt)

        loginGate.complete(Result.Success(ProviderCatalog()))
        firstLogin.join()
        runCurrent()
        assertEquals(ProviderAuthState.Idle, auth.state.value)

        coordState.value = ProviderCoordinatorState.Closed
        runCurrent()
        assertEquals("Provider settings are closed.", auth.signIn("p", "oauth", sessionToken = "t3").assertFailure())
    }

    @Test
    fun providerSessionCoordinatorCoversRefreshFailureAndQueryCacheBranches() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = MutableSharedFlow<ProviderHostEvent>(extraBufferCapacity = 16)
        var connected = false
        var failContext = true
        var failConnect = false
        var failRefresh = false
        val catalogA = ProviderCatalog(scope = "scoped", hasScopes = true)
        val host = mockk<ProviderHostGateway> {
            every { this@mockk.events } returns events
            every { isConnected() } answers { connected }
            coEvery { connect(any(), any(), any()) } answers {
                if (failConnect) Result.Failure("Connect refused")
                else {
                    connected = true
                    Result.Success(Unit)
                }
            }
            coEvery { disconnect() } answers {
                connected = false
                Result.Success(Unit)
            }
            coEvery { close() } answers {
                connected = false
                Result.Success(Unit)
            }
            coEvery { getCatalog(any()) } returns Result.Success(catalogA)
            coEvery { refreshCatalog(any()) } answers {
                if (failRefresh) Result.Failure("Refresh boom") else Result.Success(catalogA)
            }
            coEvery { queryCatalog(any(), any()) } returns Result.Success(catalogA)
        }
        val client = ProviderTestClient(
            context = { if (failContext) Result.Failure("No context") else Result.Success(ProviderContext()) },
            deviceControl = testDeviceControl(dispatcher),
            ioDispatcher = dispatcher,
            host = host,
        )
        val coordinator = client.coordinator

        assertEquals("No context", coordinator.refreshCatalog().assertFailure())
        failContext = false
        failConnect = true
        assertEquals("Connect refused", coordinator.refreshCatalog().assertFailure())

        failConnect = false
        coordinator.load().assertSuccess()
        val query = ProviderQuery(modelSearch = "gpt")
        coordinator.query(query).assertSuccess()
        coordinator.query(query).assertSuccess()

        failRefresh = true
        assertEquals("Refresh boom", coordinator.refreshCatalog().assertFailure())
        connected = false
        failRefresh = false
        coordinator.refreshCatalog().assertSuccess()

        coordinator.close()
        runCurrent()
        assertEquals("Provider settings are closed.", coordinator.load().assertFailure())
    }

    @Test
    fun dictationCoversIdleEventsCancelFailureAndOwnerFilterBranches() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val speechEvents = MutableSharedFlow<SpeechEvent>(extraBufferCapacity = 16)
        var cancelResult: Result<Unit, String> = Result.Failure("Cancel failed")
        val gateway = mockk<SpeechGateway> {
            every { events } returns speechEvents
            coEvery { isAvailable() } returns Result.Success(true)
            coEvery { start() } returns Result.Success(Unit)
            coEvery { stop() } returns Result.Success(Unit)
            coEvery { cancel() } answers { cancelResult }
        }
        val permissions = mockPermissions(MutableStateFlow(AppPermissionState(emptyList())))
        val dictation = Dictation(gateway, permissions, mockDispatchers(dispatcher))
        runCurrent()

        speechEvents.tryEmit(SpeechEvent.EndOfSpeech)
        speechEvents.tryEmit(SpeechEvent.Transcript("ignored"))
        speechEvents.tryEmit(SpeechEvent.Error("ignored"))
        runCurrent()
        assertIs<DictationState.Idle>(dictation.state.value)
        assertFalse(dictation.consumeTranscript("missing", "owner-a"))

        dictation.toggle("owner-a")
        runCurrent()
        assertIs<DictationState.Listening>(dictation.state.value)
        dictation.cancel("owner-b")
        runCurrent()
        assertIs<DictationState.Listening>(dictation.state.value)

        dictation.cancel("owner-a")
        runCurrent()
        assertIs<DictationState.Idle>(dictation.state.value)

        cancelResult = Result.Success(Unit)
        dictation.toggle("owner-a")
        runCurrent()
        speechEvents.tryEmit(SpeechEvent.Transcript("hello"))
        runCurrent()
        val idleWithTranscript = assertIs<DictationState.Idle>(dictation.state.value)
        val transcriptId = idleWithTranscript.transcript!!.id
        assertFalse(dictation.consumeTranscript(transcriptId, "owner-b"))
        assertTrue(dictation.consumeTranscript(transcriptId, "owner-a"))
        assertFalse(dictation.consumeTranscript(transcriptId, "owner-a"))
    }
}
