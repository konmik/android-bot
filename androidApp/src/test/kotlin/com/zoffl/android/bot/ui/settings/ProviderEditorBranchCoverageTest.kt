package com.zoffl.android.bot.ui.settings

import com.zoffl.android.bot.fixtures.mockAppAnalytics

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthOption
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderMethod
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.stateful.settings.ActiveAuthPrompt
import com.zoffl.android.bot.stateful.settings.PreparedAuthAnswer
import io.mockk.mockk
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.ui.settings.providereditor.EditorPhase
import com.zoffl.android.bot.ui.settings.providereditor.ProviderDefaultRequirement
import com.zoffl.android.bot.ui.settings.providereditor.ProviderEditorActivity
import com.zoffl.android.bot.ui.settings.providereditor.ProviderEditorUiState
import com.zoffl.android.bot.ui.settings.providereditor.ProviderEditorViewModel
import com.zoffl.android.bot.ui.settings.providereditor.ProviderKeyPrompt
import com.zoffl.android.bot.ui.settings.providereditor.initialNeedsDiscardFor
import com.zoffl.android.bot.ui.settings.providereditor.loadErrorText
import com.zoffl.android.bot.ui.settings.providereditor.restoreFailedDiscardPhase
import com.zoffl.android.bot.ui.settings.providereditor.transitionPhaseToDiscarding
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.verify
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderEditorBranchCoverageTest {
    private fun test(action: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            action(store)
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    private fun twoProviderCatalog(connectedDraftId: String? = null, apiConfigured: Boolean = false): ProviderCatalog {
        val other = AvailableModel("other", "m1", "Model 1")
        return ProviderCatalog(
            providers = listOf(
                ModelProvider("other", "Other", true, listOf(ProviderMethod("api_key", "API key", "Connected", true, true)), "Connected"),
                ModelProvider(
                    id = "added",
                    name = "Added",
                    configured = apiConfigured,
                    methods = listOf(
                        ProviderMethod("oauth", "OAuth", "", true, false),
                        ProviderMethod("api_key", "API key", if (apiConfigured) "Connected" else "", true, apiConfigured),
                    ),
                    status = null,
                ),
            ),
            models = listOf(other),
            defaultModel = modelRefOf(other),
            connectedDraftId = connectedDraftId,
        )
    }

    private fun newEditor(
        scenario: ProviderScenario,
        store: ViewModelStore,
        key: String = "editor",
        savedState: SavedStateHandle = SavedStateHandle(mapOf("provider" to "added", "draft-id" to "draft")),
    ): ProviderEditorViewModel =
        ProviderEditorViewModel(scenario.mock, scenario.authentication, savedState, mockAppAnalytics()).also { store.put(key, it) }

    @Test
    fun savedStateRestoresSavedAndDiscardedPhasesWithoutLoading() = test { store ->
        val scenario = ProviderScenario()
        val savedModel = newEditor(scenario, store, "saved", SavedStateHandle(mapOf("provider" to "added", "saved" to true)))
        val discardedModel = newEditor(scenario, store, "discarded", SavedStateHandle(mapOf("provider" to "added", "discarded" to true)))
        runCurrent()
        assertEquals(ProviderEditorUiState.Saved, savedModel.state.value)
        assertEquals(ProviderEditorUiState.Discarded, discardedModel.state.value)
        savedModel.discard()
        discardedModel.discard()
        runCurrent()
        assertEquals(ProviderEditorUiState.Saved, savedModel.state.value)
        assertEquals(ProviderEditorUiState.Discarded, discardedModel.state.value)
    }

    @Test
    fun loadFailurePublishesLiteralOrFallbackError() = test { store ->
        val blankScenario = ProviderScenario().apply { loadAction = { Result.Failure("   ") } }
        val blankModel = newEditor(blankScenario, store, "blank")
        val textScenario = ProviderScenario().apply { loadAction = { Result.Failure("Network down") } }
        val textModel = newEditor(textScenario, store, "text")
        runCurrent()
        assertEquals(UiText.Resource(R.string.provider_selection_error_load), assertIs<ProviderEditorUiState.Unavailable>(blankModel.state.value).error)
        assertEquals(UiText.Literal("Network down"), assertIs<ProviderEditorUiState.Unavailable>(textModel.state.value).error)
        assertEquals(UiText.Resource(R.string.provider_selection_error_load), loadErrorText(null))
        assertEquals(UiText.Literal("Boom"), loadErrorText("Boom"))
    }

    @Test
    fun submitApiKeyAndChooseKeyOptionHandlePreparedActiveIdleAndGuardBranches() = test { store ->
        val selectPrompt = AuthPrompt.Select("Region", listOf(AuthOption("us", "US"), AuthOption("eu", "EU")))
        val inputPrompt = AuthPrompt.Input(AuthInputKind.Secret, "API key")
        val release = CompletableDeferred<Unit>()
        var capturedPrepared: PreparedAuthAnswer? = null
        val scenario = ProviderScenario().apply {
            state.value = providerFixtureState(twoProviderCatalog())
            coEvery { authentication.previewPrompt("added", "api_key") } returns Result.Success(selectPrompt)
            coEvery { authentication.signIn("added", "api_key", "draft", any(), any()) } coAnswers {
                capturedPrepared = arg(3)
                val token = arg<String>(4)
                auth.value = ProviderAuthState.Active(sessionToken = token, activePrompt = ActiveAuthPrompt("p1", selectPrompt))
                release.await()
                auth.value = ProviderAuthState.Active(sessionToken = token, activePrompt = ActiveAuthPrompt("p2", inputPrompt))
                CompletableDeferred<Unit>().apply { complete(Unit) }.await()
                Result.Failure("Rejected")
            }
        }
        val model = newEditor(scenario, store)
        runCurrent()
        model.submitApiKey("ignored-on-oauth")
        model.chooseKeyOption("us")
        model.selectMethod("unknown")
        model.selectMethod("api_key")
        runCurrent()
        model.submitApiKey("not-input-prompt")
        model.chooseKeyOption("invalid-option")
        assertNull(capturedPrepared)

        model.chooseKeyOption("us")
        runCurrent()
        assertEquals(PreparedAuthAnswer(selectPrompt, "us"), capturedPrepared)
        model.selectMethod("oauth")
        model.chooseKeyOption("invalid")
        model.chooseKeyOption("eu")
        runCurrent()
        assertEquals(listOf("eu"), scenario.responses)
        model.chooseKeyOption("us")
        release.complete(Unit)
        runCurrent()
        assertEquals(UiText.Literal("Rejected"), assertIs<ProviderEditorUiState.Ready>(model.state.value).error)
        model.clearError()
        runCurrent()
        assertNull(assertIs<ProviderEditorUiState.Ready>(model.state.value).error)
    }

    @Test
    fun submitApiKeyHandlesActiveInputAndIdleAndPreviewFailedBranches() = test { store ->
        val secretPrompt = AuthPrompt.Input(AuthInputKind.Secret, "API key")
        val release = CompletableDeferred<Unit>()
        val scenario = ProviderScenario().apply {
            state.value = providerFixtureState(twoProviderCatalog())
            coEvery { authentication.previewPrompt("added", "api_key") } returns Result.Success(null)
            coEvery { authentication.signIn("added", "api_key", "draft", any(), any()) } coAnswers {
                val token = arg<String>(4)
                auth.value = ProviderAuthState.Active(sessionToken = token, activePrompt = ActiveAuthPrompt("p1", secretPrompt, error = "Invalid key"))
                release.await()
                auth.value = ProviderAuthState.Idle
                Result.Success(Unit)
            }
        }
        val model = newEditor(scenario, store)
        runCurrent()
        model.selectMethod("api_key")
        runCurrent()
        assertEquals(ProviderKeyPrompt.Idle, assertIs<ProviderEditorUiState.Ready>(model.state.value).keyPrompt)

        model.submitApiKey()
        runCurrent()
        val activeState = assertIs<ProviderEditorUiState.Ready>(model.state.value)
        assertEquals(UiText.Literal("Invalid key"), activeState.error)
        model.submitApiKey("   ")
        assertTrue(scenario.responses.isEmpty())
        model.submitApiKey("sk-live")
        runCurrent()
        assertEquals(listOf("sk-live"), scenario.responses)
        model.submitApiKey("sk-second")
        assertEquals(listOf("sk-live"), scenario.responses)
        release.complete(Unit)
        runCurrent()
        verify(atLeast = 1) { scenario.authentication.respond("sk-live", any()) }
    }

    @Test
    fun preparedSecretRejectsBlankAndAcceptsValue() = test { store ->
        val secretPrompt = AuthPrompt.Input(AuthInputKind.Secret, "API key")
        val scenario = ProviderScenario().apply {
            state.value = providerFixtureState(twoProviderCatalog())
            coEvery { authentication.previewPrompt("added", "api_key") } returns Result.Success(secretPrompt)
            coEvery { authentication.signIn("added", "api_key", "draft", any(), any()) } returns Result.Success(Unit)
        }
        val model = newEditor(scenario, store)
        runCurrent()
        model.selectMethod("api_key")
        runCurrent()
        model.submitApiKey("   ")
        runCurrent()
        coVerify(exactly = 0) { scenario.authentication.signIn(any(), any(), any(), any(), any()) }
        model.submitApiKey("sk-valid")
        runCurrent()
        coVerify(exactly = 1) { scenario.authentication.signIn("added", "api_key", "draft", PreparedAuthAnswer(secretPrompt, "sk-valid"), any()) }
    }

    @Test
    fun setUseAsDefaultAndSaveHandleOptionalAndErrorPaths() = test { store ->
        val saveGate = CompletableDeferred<Result<Unit, String>>()
        val scenario = ProviderScenario().apply {
            state.value = providerFixtureState(twoProviderCatalog(connectedDraftId = "draft"))
            coEvery { mock.saveProvider("draft") } coAnswers { saveGate.await() }
            coEvery { mock.selectProviderDefault("added") } returns Result.Failure(UiText.Literal("Default failed"))
        }
        val model = newEditor(scenario, store)
        runCurrent()
        assertEquals(ProviderDefaultRequirement.Optional, assertIs<ProviderEditorUiState.Ready>(model.state.value).defaultRequirement)
        model.setUseAsDefault(true)
        runCurrent()
        assertTrue(assertIs<ProviderEditorUiState.Ready>(model.state.value).useAsDefault)

        model.save()
        model.setUseAsDefault(false)
        model.save()
        saveGate.complete(Result.Failure("Save rejected"))
        runCurrent()
        assertEquals(UiText.Literal("Save rejected"), assertIs<ProviderEditorUiState.Ready>(model.state.value).error)

        coEvery { scenario.mock.saveProvider("draft") } returns Result.Success(Unit)
        model.save()
        runCurrent()
        assertEquals(UiText.Literal("Default failed"), assertIs<ProviderEditorUiState.Ready>(model.state.value).error)

        coEvery { scenario.mock.selectProviderDefault("added") } returns Result.Success(Unit)
        model.save()
        runCurrent()
        assertEquals(ProviderEditorUiState.Saved, model.state.value)
    }

    @Test
    fun discardCoversLoadingActiveConnectFailureAndRetry() = test { store ->
        val loadGate = CompletableDeferred<Result<ProviderCatalog, String>>()
        val loadingScenario = ProviderScenario().apply { loadAction = { loadGate.await() } }
        val loadingModel = newEditor(loadingScenario, store, "loading")
        loadingModel.discard()
        runCurrent()
        assertEquals(ProviderEditorUiState.Discarded, loadingModel.state.value)

        val connectGate = CompletableDeferred<Unit>()
        val connectedScenario = ProviderScenario().apply {
            state.value = providerFixtureState(twoProviderCatalog())
            coEvery { authentication.previewPrompt("added", "api_key") } returns Result.Success(null)
            coEvery { authentication.signIn("added", "api_key", "draft", any(), any()) } coAnswers {
                connectGate.await()
                Result.Success(Unit)
            }
            coEvery { mock.discardProvider("draft") } returns Result.Failure("")
        }
        val connectedModel = newEditor(connectedScenario, store, "connected")
        runCurrent()
        connectedModel.selectMethod("api_key")
        runCurrent()
        connectedModel.submitApiKey()
        runCurrent()
        connectedModel.discard()
        runCurrent()
        assertEquals(UiText.Resource(R.string.provider_auth_failed), assertIs<ProviderEditorUiState.Ready>(connectedModel.state.value).error)

        coEvery { connectedScenario.mock.discardProvider("draft") } returns Result.Success(Unit)
        connectedModel.discard()
        runCurrent()
        assertEquals(ProviderEditorUiState.Discarded, connectedModel.state.value)

        assertEquals(EditorPhase.DiscardingUnloaded("api_key", true), transitionPhaseToDiscarding(EditorPhase.Loading("api_key", true)))
        assertEquals(EditorPhase.Saved, transitionPhaseToDiscarding(EditorPhase.Saved))
        assertEquals(false, initialNeedsDiscardFor(EditorPhase.Loading()))
        assertNull(initialNeedsDiscardFor(EditorPhase.Loaded(activity = ProviderEditorActivity.Saving)))
        assertNull(initialNeedsDiscardFor(EditorPhase.Discarded))
        val restored = restoreFailedDiscardPhase(EditorPhase.DiscardingUnloaded("oauth", true), UiText.Literal("err"), true)
        assertEquals(EditorPhase.Loaded(selectedMethodId = "oauth", selectedAsDefault = true, error = UiText.Literal("err"), needsDiscard = true), restored)
        assertEquals(EditorPhase.Saved, restoreFailedDiscardPhase(EditorPhase.Saved, null, false))
        assertFalse(assertIs<EditorPhase.Loaded>(restoreFailedDiscardPhase(EditorPhase.Loaded(activity = ProviderEditorActivity.Saving), null, false)).needsDiscard)
    }
}
