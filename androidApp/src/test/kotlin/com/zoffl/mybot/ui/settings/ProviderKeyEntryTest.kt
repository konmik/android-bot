package com.zoffl.mybot.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.gateway.settings.AuthOption
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderMethod
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.PreparedAuthAnswer
import com.zoffl.mybot.ui.settings.providereditor.ProviderEditorViewModel
import com.zoffl.mybot.ui.settings.providereditor.ProviderKeyPrompt
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderKeyEntryTest {
    @Test
    fun anUnavailableProviderDoesNotStartAuthentication() = test { store ->
        val scenario = ProviderScenario()
        scenario.state.value = Readiness.Loading
        val model = editor(scenario, store)
        model.connectApiKey().assertFailure()
        runCurrent()
        assertNotNull(model.state.value.error)
        assertNull(model.state.value.provider)
        model.connectApiKey().assertFailure()
        coVerify(exactly = 0) { scenario.authentication.signIn(any(), any(), any(), any()) }
    }

    @Test
    fun keyPreviewFailureIsPublishedSeparatelyFromGeneralErrors() = test { store ->
        val scenario = scenario()
        coEvery { scenario.authentication.previewPrompt("added", "api_key") } returns Result.Failure("Could not load API key setup.")
        val model = editor(scenario, store)
        runCurrent()
        assertNull(model.state.value.error)
        assertEquals("Could not load API key setup.", model.state.value.keyLoadError)
        assertEquals(ProviderKeyPrompt.Idle, model.state.value.keyPrompt)
    }

    @Test
    fun preparedKeyPromptIsPassedToAuthenticationAndLivePromptsAppearInState() = test { store ->
        val scenario = scenario()
        val preview = AuthPrompt("preview", "secret", "Access token")
        val next = AuthPrompt("challenge", "select", "Choose an account", options = listOf(AuthOption("account", "Account")))
        val release = CompletableDeferred<Unit>()
        var receivedPrepared: PreparedAuthAnswer? = null
        coEvery { scenario.authentication.previewPrompt("added", "api_key") } returns Result.Success(preview)
        coEvery { scenario.authentication.signIn("added", "api_key", "draft", any()) } coAnswers {
            receivedPrepared = arg(3)
            try {
                scenario.auth.value = ProviderAuthState(running = true, prompt = next)
                release.await()
                scenario.state.value = providerFixtureState(catalog().copy(connectedDraftId = "draft"))
                Result.Success(Unit)
            } finally {
                scenario.auth.value = ProviderAuthState()
            }
        }
        val model = editor(scenario, store)
        runCurrent()
        assertEquals(ProviderKeyPrompt.Prepared(preview), model.state.value.keyPrompt)

        val attempt = async(start = CoroutineStart.UNDISPATCHED) {
            model.connectApiKey(PreparedAuthAnswer(preview, "token"))
        }
        runCurrent()
        assertEquals(PreparedAuthAnswer(preview, "token"), receivedPrepared)
        assertEquals(ProviderKeyPrompt.Active(next), model.state.value.keyPrompt)

        model.choose(next.id, next.options.single().id).assertSuccess()
        assertEquals(listOf(next.id to "account"), scenario.responses)
        release.complete(Unit)
        attempt.await().assertSuccess()
        runCurrent()
        assertTrue(model.state.value.draftConnected)
        assertEquals(ProviderKeyPrompt.Idle, model.state.value.keyPrompt)
    }

    @Test
    fun cancellingWhileWaitingForTheProviderCancelsSignInAndDiscardsTheDraft() = test { store ->
        val scenario = scenario(configured = true)
        val cancelled = CompletableDeferred<Unit>()
        coEvery { scenario.authentication.signIn("added", "api_key", "draft", any()) } coAnswers {
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val model = editor(scenario, store)
        runCurrent()
        val attempt = async(start = CoroutineStart.UNDISPATCHED) { model.connectApiKey() }
        runCurrent()
        assertEquals(ProviderKeyPrompt.Waiting, model.state.value.keyPrompt)
        model.connectApiKey().assertSuccess()

        model.discard().assertSuccess()
        runCurrent()
        assertTrue(cancelled.isCompleted)
        assertTrue(attempt.isCancelled)
        coVerify(exactly = 1) { scenario.authentication.signIn("added", "api_key", "draft", any()) }
        coVerify(exactly = 1) { scenario.mock.discardProvider("draft") }
    }

    @Test
    fun aConnectedDraftStaysConnectedWhenDiscardFails() = test { store ->
        val scenario = scenario()
        scenario.state.value = providerFixtureState(catalog().copy(connectedDraftId = "draft"))
        coEvery { scenario.mock.discardProvider("draft") } returns Result.Failure("Unable to discard draft")
        val model = editor(scenario, store)
        runCurrent()

        assertEquals("Unable to discard draft", model.discard().assertFailure())
        runCurrent()
        assertTrue(model.state.value.draftConnected)
        assertEquals("Unable to discard draft", model.state.value.error)
        coVerify(exactly = 1) { scenario.mock.discardProvider("draft") }
    }

    private fun test(block: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            block(store)
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    private fun editor(scenario: ProviderScenario, store: ViewModelStore) =
        ProviderEditorViewModel(scenario.mock, scenario.authentication, SavedStateHandle(
            mapOf("provider" to "added", "draft-id" to "draft"),
        )).also { store.put("editor", it) }

    private fun scenario(configured: Boolean = false) = ProviderScenario().apply {
        state.value = providerFixtureState(catalog(configured))
        coEvery { mock.discardProvider(any()) } returns Result.Success(Unit)
    }

    private fun catalog(configured: Boolean = false): ProviderCatalog {
        val methods = listOf(
            ProviderMethod("api_key", "API key", "", true, configured = configured),
            ProviderMethod("oauth", "OAuth", "", true),
        )
        return ProviderCatalog(providers = listOf(ModelProvider("added", "Added", configured, methods, null)))
    }
}
