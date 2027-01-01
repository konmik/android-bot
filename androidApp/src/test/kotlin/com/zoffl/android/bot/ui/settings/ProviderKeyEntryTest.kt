package com.zoffl.android.bot.ui.settings

import com.zoffl.android.bot.fixtures.mockAppAnalytics

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthOption
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderMethod
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ActiveAuthPrompt
import com.zoffl.android.bot.stateful.settings.PreparedAuthAnswer
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import io.mockk.mockk
import com.zoffl.android.bot.ui.settings.providereditor.ProviderEditorUiState
import com.zoffl.android.bot.ui.settings.providereditor.ProviderEditorViewModel
import com.zoffl.android.bot.ui.settings.providereditor.ProviderKeyPrompt
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
import io.mockk.coVerify
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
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
        model.submitApiKey()
        runCurrent()
        assertNotNull(assertIs<ProviderEditorUiState.Unavailable>(model.state.value).error)
        coVerify(exactly = 0) { scenario.authentication.signIn(any(), any(), any(), any(), any()) }
    }

    @Test
    fun keyPreviewFailureIsPublishedSeparatelyFromGeneralErrors() = test { store ->
        val scenario = scenario()
        coEvery { scenario.authentication.previewPrompt("added", "api_key") } returns Result.Failure(UiText.Resource(R.string.provider_editor_error_load_key_setup))
        val model = editor(scenario, store)
        runCurrent()
        val oauthReady = assertIs<ProviderEditorUiState.Ready>(model.state.value)
        assertNull(oauthReady.error)
        assertEquals(ProviderKeyPrompt.Idle, oauthReady.keyPrompt)

        model.selectMethod("api_key")
        runCurrent()
        val apiKeyReady = assertIs<ProviderEditorUiState.Ready>(model.state.value)
        assertNull(apiKeyReady.error)
        assertEquals(
            ProviderKeyPrompt.PreviewFailed(UiText.Resource(R.string.provider_editor_error_load_key_setup)),
            apiKeyReady.keyPrompt,
        )
    }

    @Test
    fun preparedKeyPromptIsPassedToAuthenticationAndLivePromptsAppearInState() = test { store ->
        val scenario = scenario()
        val preview = AuthPrompt.Input(AuthInputKind.Secret, "Access token")
        val next = AuthPrompt.Select("Choose an account", options = listOf(AuthOption("account", "Account")))
        val release = CompletableDeferred<Unit>()
        var receivedPrepared: PreparedAuthAnswer? = null
        coEvery { scenario.authentication.previewPrompt("added", "api_key") } returns Result.Success(preview)
        coEvery { scenario.authentication.signIn("added", "api_key", "draft", any(), any()) } coAnswers {
            receivedPrepared = arg(3)
            try {
                scenario.auth.value = ProviderAuthState.Active(sessionToken = arg(4), activePrompt = ActiveAuthPrompt("p1", next))
                release.await()
                scenario.state.value = providerFixtureState(catalog().copy(connectedDraftId = "draft"))
                Result.Success(Unit)
            } finally {
                scenario.auth.value = ProviderAuthState.Idle
            }
        }
        val model = editor(scenario, store)
        runCurrent()
        model.selectMethod("api_key")
        runCurrent()
        assertEquals(ProviderKeyPrompt.Prepared(preview), assertIs<ProviderEditorUiState.Ready>(model.state.value).keyPrompt)

        model.submitApiKey("token")
        runCurrent()
        assertEquals(PreparedAuthAnswer(preview, "token"), receivedPrepared)
        assertEquals(ProviderKeyPrompt.Active("p1", next), assertIs<ProviderEditorUiState.Ready>(model.state.value).keyPrompt)

        model.chooseKeyOption(next.options.single().id)
        assertEquals(listOf("account"), scenario.responses)
        release.complete(Unit)
        runCurrent()
        val ready = assertIs<ProviderEditorUiState.Ready>(model.state.value)
        assertTrue(ready.draftConnected)
        assertEquals(ProviderKeyPrompt.Idle, ready.keyPrompt)
    }

    @Test
    fun cancellingWhileWaitingForTheProviderCancelsSignInAndDiscardsTheDraft() = test { store ->
        val scenario = scenario(configured = true)
        val cancelled = CompletableDeferred<Unit>()
        coEvery { scenario.authentication.signIn("added", "api_key", "draft", any(), any()) } coAnswers {
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val model = editor(scenario, store)
        runCurrent()
        model.selectMethod("api_key")
        model.submitApiKey()
        runCurrent()
        assertEquals(ProviderKeyPrompt.Waiting, assertIs<ProviderEditorUiState.Ready>(model.state.value).keyPrompt)
        model.submitApiKey()

        model.discard()
        runCurrent()
        assertTrue(cancelled.isCompleted)
        assertIs<ProviderEditorUiState.Discarded>(model.state.value)
        coVerify(exactly = 1) { scenario.authentication.signIn("added", "api_key", "draft", any(), any()) }
        coVerify(exactly = 1) { scenario.mock.discardProvider("draft") }
    }

    @Test
    fun aConnectedDraftStaysConnectedWhenDiscardFails() = test { store ->
        val scenario = scenario()
        scenario.state.value = providerFixtureState(catalog().copy(connectedDraftId = "draft"))
        coEvery { scenario.mock.discardProvider("draft") } returns Result.Failure("Unable to discard draft")
        val model = editor(scenario, store)
        runCurrent()

        model.discard()
        runCurrent()
        val ready = assertIs<ProviderEditorUiState.Ready>(model.state.value)
        assertTrue(ready.draftConnected)
        assertEquals(UiText.Literal("Unable to discard draft"), ready.error)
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
        ), mockAppAnalytics()).also { store.put("editor", it) }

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
