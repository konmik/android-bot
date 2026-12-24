package com.zoffl.android.bot.ui

import android.app.Activity
import com.zoffl.android.bot.fixtures.mockAnalyticsTracker
import android.content.Intent
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.result.ActivityResult
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.R
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.fixtures.mockPermissions
import com.zoffl.android.bot.gateway.permissions.AppPermission
import com.zoffl.android.bot.gateway.permissions.AppPermissionState
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.gateway.settings.AndroidBrowserLauncher
import com.zoffl.android.bot.gateway.settings.AndroidClipboard
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthOption
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderContext
import com.zoffl.android.bot.gateway.settings.ProviderMethod
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.gateway.speech.SpeechEvent
import com.zoffl.android.bot.gateway.speech.SpeechGateway
import com.zoffl.android.bot.stateful.permissions.PermissionLaunchDecision
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.CachedProviderQuery
import com.zoffl.android.bot.stateful.settings.CoordinatorInternals
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.stateful.settings.ProviderCoordinatorCatalog
import com.zoffl.android.bot.stateful.settings.ProviderSetupState
import com.zoffl.android.bot.stateful.settings.clearLoadedRefreshError
import com.zoffl.android.bot.stateful.settings.isActivatedOwner
import com.zoffl.android.bot.stateful.settings.isConnectionActive
import com.zoffl.android.bot.stateful.settings.isMatchingActiveCatalog
import com.zoffl.android.bot.stateful.settings.isMatchingCatalogVersion
import com.zoffl.android.bot.stateful.settings.promoteCachedQuery
import com.zoffl.android.bot.stateful.settings.shouldApplyConnectRefreshFailure
import com.zoffl.android.bot.stateful.settings.shouldApplyFetchRefreshFailure
import com.zoffl.android.bot.stateful.speech.Dictation
import com.zoffl.android.bot.stateful.speech.DictationState
import com.zoffl.android.bot.ui.chat.HistoryViewportAnchor
import com.zoffl.android.bot.ui.chat.isSameAnchor
import com.zoffl.android.bot.ui.main.runtimePermissionName
import com.zoffl.android.bot.ui.main.shouldCancelAfterDecision
import com.zoffl.android.bot.ui.settings.ProviderScenario
import com.zoffl.android.bot.ui.settings.defaultmodel.DefaultModelUiState
import com.zoffl.android.bot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.android.bot.ui.settings.providerauth.ProviderAuthStage
import com.zoffl.android.bot.ui.settings.providerauth.ProviderAuthViewModel
import com.zoffl.android.bot.ui.settings.providereditor.EditorPhase
import com.zoffl.android.bot.ui.settings.providereditor.ProviderDefaultRequirement
import com.zoffl.android.bot.ui.settings.providereditor.ProviderEditorActivity
import com.zoffl.android.bot.ui.settings.providereditor.ProviderEditorUiState
import com.zoffl.android.bot.ui.settings.providereditor.ProviderEditorViewModel
import com.zoffl.android.bot.ui.settings.providereditor.ProviderKeyPrompt
import com.zoffl.android.bot.ui.settings.providereditor.ProviderMethodOption
import com.zoffl.android.bot.ui.settings.providereditor.authErrorText
import com.zoffl.android.bot.ui.settings.providereditor.canChooseActiveOption
import com.zoffl.android.bot.ui.settings.providereditor.canSaveReady
import com.zoffl.android.bot.ui.settings.providereditor.canSubmitActiveInput
import com.zoffl.android.bot.ui.settings.providereditor.connectingTokenOf
import com.zoffl.android.bot.ui.settings.providereditor.hasInteractiveApiKeyMethod
import com.zoffl.android.bot.ui.settings.providereditor.idleLoadedPhase
import com.zoffl.android.bot.ui.settings.providereditor.idleUnconnectedPhase
import com.zoffl.android.bot.ui.settings.providereditor.isBlankSecretAnswer
import com.zoffl.android.bot.ui.settings.providereditor.isDiscardingPhase
import com.zoffl.android.bot.ui.settings.providereditor.isReadyForApiKeyEntry
import com.zoffl.android.bot.ui.settings.providereditor.isSavableLoadedPhase
import com.zoffl.android.bot.ui.settings.providerFixtureState
import com.zoffl.android.bot.ui.settings.providereditor.isSavingPhase
import com.zoffl.android.bot.ui.settings.searchengine.DefaultEngineState
import com.zoffl.android.bot.ui.settings.searchengine.SearchEngineUiState
import com.zoffl.android.bot.ui.settings.searchengine.canDisplayDeleteModal
import com.zoffl.android.bot.ui.settings.searchengine.toggleVisibility
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UiAndBranchCoverageTest {
    @Test
    fun uiHelpersCoverAnchorPermissionAndSearchEngineBranches() {
        val anchor1 = HistoryViewportAnchor("k1", 0, "k0", 1L, null, 42L)
        val anchor2 = anchor1.copy(requestId = 42L)
        val anchor3 = anchor1.copy(requestId = 99L)
        assertFalse(isSameAnchor(null, anchor1))
        assertFalse(isSameAnchor(anchor1, null))
        assertTrue(isSameAnchor(anchor1, anchor2))
        assertFalse(isSameAnchor(anchor1, anchor3))

        assertNotNull(runtimePermissionName(AppPermission.Microphone))
        assertNull(runtimePermissionName(AppPermission.ExactAlarms))

        val activity = mockk<Activity> { every { packageName } returns "com.zoffl.android.bot" }
        val runtimeLauncher = mockk<ManagedActivityResultLauncher<String, Boolean>> {
            every { launch(any()) } just runs
        }
        val settingsLauncher = mockk<ManagedActivityResultLauncher<Intent, ActivityResult>> {
            every { launch(any()) } throws IllegalStateException("No activity")
        }
        assertFalse(shouldCancelAfterDecision(activity, null, runtimeLauncher, settingsLauncher))
        assertFalse(shouldCancelAfterDecision(activity, PermissionLaunchDecision.Runtime(AppPermission.Microphone, "perm"), runtimeLauncher, settingsLauncher))
        assertTrue(shouldCancelAfterDecision(activity, PermissionLaunchDecision.Runtime(AppPermission.Microphone, "perm"), null, settingsLauncher))
        assertTrue(shouldCancelAfterDecision(activity, PermissionLaunchDecision.Settings(AppPermission.ExactAlarms, "action"), runtimeLauncher, settingsLauncher))
        assertTrue(shouldCancelAfterDecision(activity, PermissionLaunchDecision.AppDetails(AppPermission.Microphone), runtimeLauncher, null))

        assertTrue(toggleVisibility(false, mutating = false))
        assertFalse(toggleVisibility(true, mutating = false))
        assertFalse(toggleVisibility(false, mutating = true))
        assertTrue(toggleVisibility(true, mutating = true))

        val loaded = SearchEngineUiState.Loaded(
            engine = SearchEngine("brave", "Brave", hasApiKey = true, requiresKey = true),
            savedKey = "k",
            defaultState = DefaultEngineState.Selectable,
        )
        assertFalse(canDisplayDeleteModal(null, adding = false, mutating = false))
        assertFalse(canDisplayDeleteModal(loaded, adding = true, mutating = false))
        assertTrue(canDisplayDeleteModal(loaded, adding = true, mutating = true))
        assertTrue(canDisplayDeleteModal(loaded, adding = false, mutating = false))
    }

    @Test
    fun defaultModelCoversCanonicalRefreshErrorSetupFailureAndNotSetUpBranches() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val queryGate = CompletableDeferred<Result<ProviderCatalog, String>>()
            val refreshScenario = ProviderScenario().apply {
                state.value = providerFixtureState(ProviderCatalog(refreshError = "Refresh failed"))
                refreshAction = { Result.Failure("skip") }
                queryAction = { queryGate.await() }
            }
            val vm = DefaultModelViewModel(refreshScenario.mock, mockAnalyticsTracker()).also { store.put("dm-refresh", it) }
            runCurrent()
            assertEquals(DefaultModelUiState.Loading, vm.state.value)
            queryGate.cancel()
            runCurrent()
            assertEquals(UiText.Literal("Refresh failed"), assertIs<DefaultModelUiState.Failed>(vm.state.value).error)

            val setupGate = CompletableDeferred<Result<ProviderCatalog, String>>()
            val setupScenario = ProviderScenario().apply {
                state.value = Readiness.Partial(ProviderSetupState.Failed(UiText.Literal("Setup error")))
                refreshAction = { Result.Failure("skip") }
                queryAction = { setupGate.await() }
            }
            val setupVm = DefaultModelViewModel(setupScenario.mock, mockAnalyticsTracker()).also { store.put("dm-setup", it) }
            runCurrent()
            setupGate.cancel()
            runCurrent()
            assertEquals(UiText.Literal("Setup error"), assertIs<DefaultModelUiState.Failed>(setupVm.state.value).error)

            val notSetUpGate = CompletableDeferred<Result<ProviderCatalog, String>>()
            val notSetUpScenario = ProviderScenario().apply {
                state.value = Readiness.NotSetUp
                refreshAction = { Result.Failure("skip") }
                queryAction = { notSetUpGate.await() }
            }
            val notSetUpVm = DefaultModelViewModel(notSetUpScenario.mock, mockAnalyticsTracker()).also { store.put("dm-notsetup", it) }
            runCurrent()
            notSetUpGate.cancel()
            runCurrent()
            assertEquals(UiText.Resource(R.string.default_model_error_load), assertIs<DefaultModelUiState.Failed>(notSetUpVm.state.value).error)
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun dictationCoversAvailabilityPermissionStartStopAndCancellationBranches() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = MutableSharedFlow<SpeechEvent>(extraBufferCapacity = 16)
        val perms = MutableStateFlow(AppPermissionState(listOf(AppPermission.Microphone)))
        var availableResult: Result<Boolean, String> = Result.Failure("Speech service down")
        var startResult: Result<Unit, String> = Result.Failure("Mic busy")
        var stopResult: Result<Unit, String> = Result.Failure("Stop failed")
        val gateway = mockk<SpeechGateway> {
            every { this@mockk.events } returns events
            coEvery { isAvailable() } answers { availableResult }
            coEvery { start() } answers { startResult }
            coEvery { stop() } answers { stopResult }
            coEvery { cancel() } returns Result.Success(Unit)
        }
        val dictation = Dictation(gateway, mockPermissions(perms), mockDispatchers(dispatcher))
        runCurrent()

        dictation.toggle("o1")
        runCurrent()
        assertEquals(UiText.Literal("Speech service down"), assertIs<DictationState.Idle>(dictation.state.value).error)

        availableResult = Result.Success(false)
        dictation.toggle("o1")
        runCurrent()
        assertEquals(UiText.Resource(R.string.dictation_error_unavailable), assertIs<DictationState.Idle>(dictation.state.value).error)

        availableResult = Result.Success(true)
        dictation.toggle("o1")
        runCurrent()
        assertEquals(UiText.Resource(R.string.dictation_error_grant_microphone), assertIs<DictationState.Idle>(dictation.state.value).error)

        perms.value = AppPermissionState(emptyList())
        runCurrent()
        dictation.toggle("o1")
        runCurrent()
        assertEquals(UiText.Literal("Mic busy"), assertIs<DictationState.Idle>(dictation.state.value).error)

        startResult = Result.Success(Unit)
        dictation.toggle("o1")
        runCurrent()
        assertIs<DictationState.Listening>(dictation.state.value)
        dictation.toggle("o2")
        runCurrent()
        assertIs<DictationState.Listening>(dictation.state.value)

        dictation.toggle("o1")
        runCurrent()
        assertEquals(UiText.Literal("Stop failed"), assertIs<DictationState.Idle>(dictation.state.value).error)

        stopResult = Result.Success(Unit)
        dictation.toggle("o1")
        runCurrent()
        events.tryEmit(SpeechEvent.EndOfSpeech)
        runCurrent()
        assertIs<DictationState.Finishing>(dictation.state.value)
        events.tryEmit(SpeechEvent.Error("Recognizer crashed"))
        runCurrent()
        assertEquals(UiText.Literal("Recognizer crashed"), assertIs<DictationState.Idle>(dictation.state.value).error)

        val startGate = CompletableDeferred<Result<Unit, String>>()
        coEvery { gateway.start() } coAnswers { startGate.await() }
        val startJob = launch { dictation.toggle("o1") }
        runCurrent()
        startJob.cancel()
        runCurrent()
        assertIs<DictationState.Idle>(dictation.state.value)
    }

    @Test
    fun providerEditorAndAuthCoverAdditionalNoOpAndSuccessBranches() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val catalog = ProviderCatalog(
                providers = listOf(
                    ModelProvider(
                        id = "p1",
                        name = "P1",
                        configured = false,
                        methods = listOf(
                            ProviderMethod("api_key", "API key", "", true, false),
                            ProviderMethod("env", "Env", "", false, false),
                        ),
                        status = null,
                    ),
                ),
            )
            val scenario = ProviderScenario().apply {
                state.value = providerFixtureState(catalog)
                coEvery { authentication.previewPrompt("p1", "api_key") } returns Result.Failure(UiText.Literal("Preview failed"))
                coEvery { authentication.signIn("p1", "api_key", any(), any(), any()) } returns Result.Success(Unit)
            }
            val editor = ProviderEditorViewModel(
                scenario.mock,
                scenario.authentication,
                SavedStateHandle(mapOf("provider" to "p1", "draft-id" to "d1")),
                mockAnalyticsTracker(),
            ).also { store.put("ed-extra", it) }
            runCurrent()
            editor.chooseKeyOption("none")
            editor.save()
            editor.clearError()
            editor.setUseAsDefault(false)
            editor.selectMethod("env")
            runCurrent()
            editor.submitApiKey("ignored-non-interactive")
            editor.selectMethod("api_key")
            runCurrent()
            editor.submitApiKey()
            runCurrent()
            editor.discard()
            runCurrent()
            assertEquals(ProviderEditorUiState.Discarded, editor.state.value)

            val browser = mockk<AndroidBrowserLauncher> { coEvery { openBrowser(any()) } returns Result.Success(Unit) }
            val clipboard = mockk<AndroidClipboard> { coEvery { copy(any()) } returns Result.Success(Unit) }
            val blankLoadScenario = ProviderScenario().apply { loadAction = { Result.Failure("   ") } }
            val blankAuth = ProviderAuthViewModel(
                blankLoadScenario.mock,
                blankLoadScenario.authentication,
                browser,
                clipboard,
                SavedStateHandle(mapOf("provider" to "p1", "method" to "oauth")),
                mockAnalyticsTracker(),
            ).also { store.put("auth-blank", it) }
            runCurrent()
            assertEquals(UiText.Resource(R.string.provider_selection_error_load), assertIs<ProviderAuthStage.Failed>(blankAuth.state.value.stage).error)
            blankAuth.openBrowserAndCopyCode("https://ignored.test", "123")
            blankAuth.copyUrl("https://ignored.test")
            blankAuth.cancel()
            runCurrent()
            assertEquals(ProviderAuthStage.Cancelled, blankAuth.state.value.stage)

            val okScenario = ProviderScenario().apply {
                loginAction = { _, _ -> Result.Success(catalog) }
            }
            val okAuth = ProviderAuthViewModel(
                okScenario.mock,
                okScenario.authentication,
                browser,
                clipboard,
                SavedStateHandle(mapOf("provider" to "p1", "method" to "oauth")),
                mockAnalyticsTracker(),
            ).also { store.put("auth-ok", it) }
            runCurrent()
            assertEquals(ProviderAuthStage.Finished, okAuth.state.value.stage)
            assertEquals(ProviderAuthState.Idle, okScenario.auth.value)
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun pureProviderEditorAndCoordinatorStatePredicatesCoverAllBranches() {
        val interactiveApi = ProviderMethodOption("api_key", "API", null, interactive = true, configured = false, selected = true)
        val nonInteractive = ProviderMethodOption("env", "Env", null, interactive = false, configured = true, selected = true)
        val ready = ProviderEditorUiState.Ready(
            draftId = "d1",
            providerName = "P",
            configured = false,
            methods = listOf(interactiveApi),
            selectedMethod = interactiveApi,
            draftConnected = false,
            defaultRequirement = ProviderDefaultRequirement.Optional,
            useAsDefault = false,
            keyPrompt = ProviderKeyPrompt.Idle,
        )
        assertFalse(canSaveReady(ready, null))
        assertFalse(canSaveReady(ready.copy(activity = ProviderEditorActivity.Saving), null))
        assertFalse(canSaveReady(ready.copy(draftConnected = true), "tok"))
        assertTrue(canSaveReady(ready.copy(draftConnected = true), null))
        assertTrue(canSaveReady(ready.copy(selectedMethod = nonInteractive), null))
        assertFalse(hasInteractiveApiKeyMethod(null))
        assertFalse(hasInteractiveApiKeyMethod(ModelProvider("p", "P", false, listOf(ProviderMethod("api_key", "K", "", false, false)), null)))
        assertTrue(hasInteractiveApiKeyMethod(ModelProvider("p", "P", false, listOf(ProviderMethod("api_key", "K", "", true, false)), null)))
        assertNull(idleUnconnectedPhase(EditorPhase.Saved))
        assertNull(idleUnconnectedPhase(EditorPhase.Loaded(activity = ProviderEditorActivity.Saving)))
        assertNull(idleUnconnectedPhase(EditorPhase.Loaded(connectingToken = "t")))
        assertNotNull(idleUnconnectedPhase(EditorPhase.Loaded()))
        assertNull(idleLoadedPhase(EditorPhase.Saved))
        assertNull(idleLoadedPhase(EditorPhase.Loaded(activity = ProviderEditorActivity.Discarding)))
        assertNotNull(idleLoadedPhase(EditorPhase.Loaded()))
        assertTrue(isReadyForApiKeyEntry(ready))
        assertFalse(isReadyForApiKeyEntry(ready.copy(activity = ProviderEditorActivity.Saving)))
        assertFalse(isReadyForApiKeyEntry(ready.copy(draftConnected = true)))
        assertFalse(isReadyForApiKeyEntry(ready.copy(selectedMethod = nonInteractive)))
        assertFalse(isReadyForApiKeyEntry(ready.copy(selectedMethod = interactiveApi.copy(interactive = false))))

        val textPrompt = AuthPrompt.Input(AuthInputKind.Text, "M")
        val secretPrompt = AuthPrompt.Input(AuthInputKind.Secret, "S")
        val selectPrompt = AuthPrompt.Select("Pick", listOf(AuthOption("a", "A")))
        assertFalse(isBlankSecretAnswer(textPrompt, ""))
        assertTrue(isBlankSecretAnswer(secretPrompt, " "))
        assertFalse(isBlankSecretAnswer(secretPrompt, "x"))
        assertFalse(canSubmitActiveInput(ProviderKeyPrompt.Active("1", selectPrompt), "x"))
        assertFalse(canSubmitActiveInput(ProviderKeyPrompt.Active("1", textPrompt, submitting = true), "x"))
        assertTrue(canSubmitActiveInput(ProviderKeyPrompt.Active("1", textPrompt, submitting = false), ""))
        assertFalse(canChooseActiveOption(ProviderKeyPrompt.Active("1", textPrompt), "a"))
        assertFalse(canChooseActiveOption(ProviderKeyPrompt.Active("1", selectPrompt, submitting = true), "a"))
        assertFalse(canChooseActiveOption(ProviderKeyPrompt.Active("1", selectPrompt, submitting = false), "b"))
        assertTrue(canChooseActiveOption(ProviderKeyPrompt.Active("1", selectPrompt, submitting = false), "a"))
        assertNull(connectingTokenOf(EditorPhase.Saved))
        assertEquals("t", connectingTokenOf(EditorPhase.Loaded(connectingToken = "t")))
        assertFalse(isSavableLoadedPhase(ready, EditorPhase.Saved))
        assertTrue(isSavableLoadedPhase(ready.copy(draftConnected = true), EditorPhase.Loaded()))
        assertFalse(isSavingPhase(EditorPhase.Saved))
        assertFalse(isSavingPhase(EditorPhase.Loaded()))
        assertTrue(isSavingPhase(EditorPhase.Loaded(activity = ProviderEditorActivity.Saving)))
        assertFalse(isDiscardingPhase(EditorPhase.Saved))
        assertFalse(isDiscardingPhase(EditorPhase.Loaded()))
        assertTrue(isDiscardingPhase(EditorPhase.DiscardingUnloaded()))
        assertTrue(isDiscardingPhase(EditorPhase.Loaded(activity = ProviderEditorActivity.Discarding)))
        assertEquals(UiText.Resource(R.string.provider_auth_failed), authErrorText(null))
        assertEquals(UiText.Literal("e"), authErrorText("e"))

        val closed = CoordinatorInternals(available = false)
        val active = CoordinatorInternals(available = true, activeOwner = "o1", connectionEpoch = 2L, catalogVersion = 3L)
        val loadedErr = active.copy(activeOwner = null, content = ProviderCoordinatorCatalog.Loaded(ProviderCatalog(refreshError = "err")))
        val loadedClean = active.copy(activeOwner = null, content = ProviderCoordinatorCatalog.Loaded(ProviderCatalog()))
        assertEquals(closed, clearLoadedRefreshError(closed))
        assertFalse(isConnectionActive(closed, 2L))
        assertFalse(isConnectionActive(active.copy(activeOwner = null), 2L))
        assertFalse(isConnectionActive(active, 1L))
        assertTrue(isConnectionActive(active, 2L))
        assertFalse(isActivatedOwner(closed, "o1"))
        assertFalse(isActivatedOwner(active, "o2"))
        assertTrue(isActivatedOwner(active, "o1"))
        val ctx = ProviderContext()
        val q = ProviderQuery("a")
        val cached = CachedProviderQuery(ctx, q, ProviderCatalog())
        assertEquals(closed, promoteCachedQuery(closed, ctx, q))
        assertEquals(active, promoteCachedQuery(active, ctx, q))
        assertEquals(listOf(cached), promoteCachedQuery(active.copy(queries = listOf(cached)), ctx, q).queries)
        assertFalse(isMatchingActiveCatalog(active, 2L, 9L))
        assertTrue(isMatchingActiveCatalog(active, 2L, 3L))
        assertFalse(isMatchingCatalogVersion(closed, 3L))
        assertFalse(shouldApplyConnectRefreshFailure(active, 3L))
        assertFalse(shouldApplyConnectRefreshFailure(loadedErr, 3L))
        assertTrue(shouldApplyConnectRefreshFailure(loadedClean, 3L))
        assertFalse(shouldApplyFetchRefreshFailure(closed, 3L, 2L, true))
        assertTrue(shouldApplyFetchRefreshFailure(active, 3L, 2L, true))
        assertFalse(shouldApplyFetchRefreshFailure(loadedClean, 3L, 2L, false))
        assertTrue(shouldApplyFetchRefreshFailure(active.copy(activeOwner = null), 3L, 2L, false))
    }
}
