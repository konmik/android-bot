package com.zoffl.android.bot.ui.settings

import androidx.lifecycle.SavedStateHandle
import com.zoffl.android.bot.fixtures.mockAnalyticsTracker
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.fixtures.fixtureProviderAuth
import com.zoffl.android.bot.gateway.settings.AndroidBrowserLauncher
import com.zoffl.android.bot.gateway.settings.AndroidClipboard
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderMethod
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.ui.settings.providerauth.ProviderAuthStage
import com.zoffl.android.bot.ui.settings.providereditor.ProviderDefaultRequirement
import com.zoffl.android.bot.ui.settings.providereditor.ProviderEditorActivity
import com.zoffl.android.bot.ui.settings.providereditor.ProviderEditorUiState
import com.zoffl.android.bot.ui.settings.providereditor.ProviderEditorViewModel
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderDefaultSelectionTest {
    private val old = AvailableModel("old", "old-model", "Old model")
    private val added = AvailableModel("added", "new-model", "New model")

    private fun catalog(configured: Boolean) = ProviderCatalog(
        providers = listOf(ModelProvider("old", "Old", configured, emptyList(), null),
            ModelProvider("added", "Added", false, listOf(ProviderMethod("oauth", "Account", "", true)), null)),
        models = listOf(old, added), defaultModel = modelRefOf(old).takeIf { configured },
    )

    private fun test(action: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try { action(store) } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    @Test fun firstProviderIsMarkedRequiredAndLaterProviderIsOptional() = test { store ->
        val session = ProviderScenario().apply { state.value = providerFixtureState(catalog(false)) }
        val first = ProviderEditorViewModel(session.mock, session.authentication, SavedStateHandle(mapOf("provider" to "added")), mockAnalyticsTracker())
        store.put("first", first)
        runCurrent()
        assertEquals(ProviderDefaultRequirement.FirstProvider, assertIs<ProviderEditorUiState.Ready>(first.state.value).defaultRequirement)

        session.state.value = providerFixtureState(catalog(true).copy(defaultModel = null))
        val later = ProviderEditorViewModel(session.mock, session.authentication, SavedStateHandle(mapOf("provider" to "added")), mockAnalyticsTracker())
        store.put("later", later)
        runCurrent()
        val laterReady = assertIs<ProviderEditorUiState.Ready>(later.state.value)
        assertEquals(ProviderDefaultRequirement.Optional, laterReady.defaultRequirement)
    }

    @Test fun editorTracksDraftConnectionOnlyForItsOwnDraftId() = test { store ->
        val catalog = catalog(true)
        val session = ProviderScenario().apply { state.value = providerFixtureState(catalog) }
        val model = editor(session, store)
        runCurrent()
        val ready = assertIs<ProviderEditorUiState.Ready>(model.state.value)
        assertFalse(ready.draftConnected)
        assertEquals("draft", ready.draftId)

        session.state.value = providerFixtureState(catalog.copy(connectedDraftId = "other-draft"))
        runCurrent()
        assertFalse(assertIs<ProviderEditorUiState.Ready>(model.state.value).draftConnected)
        session.state.value = providerFixtureState(catalog.copy(connectedDraftId = "draft"))
        runCurrent()
        assertTrue(assertIs<ProviderEditorUiState.Ready>(model.state.value).draftConnected)
    }

    @Test fun noninteractiveEditorRetriesAndWaitsForDefaultPersistence() = test { store ->
        val configured = catalog(true).copy(providers = catalog(true).providers.map { provider ->
            if (provider.id == "added") provider.copy(configured = true,
                methods = listOf(ProviderMethod("api_key", "Environment", "Configured", false, configured = true))) else provider
        })
        val session = ProviderScenario().apply { state.value = providerFixtureState(configured) }
        val model = ProviderEditorViewModel(session.mock, session.authentication, SavedStateHandle(mapOf("provider" to "added")), mockAnalyticsTracker())
        store.put("editor", model)
        runCurrent()
        model.setUseAsDefault(true)
        coEvery { session.mock.selectProviderDefault("added") } returns Result.Failure(UiText.Literal("Could not save"))
        model.save()
        runCurrent()
        assertEquals(UiText.Literal("Could not save"), assertIs<ProviderEditorUiState.Ready>(model.state.value).error)

        val persisted = CompletableDeferred<Unit>()
        coEvery { session.mock.selectProviderDefault("added") } coAnswers { persisted.await(); Result.Success(Unit) }
        model.save()
        runCurrent()
        assertEquals(ProviderEditorActivity.Saving, assertIs<ProviderEditorUiState.Ready>(model.state.value).activity)
        persisted.complete(Unit)
        runCurrent()
        assertIs<ProviderEditorUiState.Saved>(model.state.value)
        coVerify(exactly = 2) { session.mock.selectProviderDefault("added") }
    }

    @Test fun stagedAuthenticationCompletesWithoutChangingDefault() = test { store ->
        val session = ProviderScenario().apply { state.value = providerFixtureState(catalog(true)) }
        coEvery { session.authentication.signIn("added", "oauth", "draft", any(), any()) } coAnswers {
            session.state.value = providerFixtureState(catalog(true).copy(connectedDraftId = "draft"))
            Result.Success(Unit)
        }
        val model = fixtureProviderAuth(session.mock, session.authentication, mockk<AndroidBrowserLauncher>(), mockk<AndroidClipboard>(), "added", "oauth",
            savedState = SavedStateHandle(mapOf("draft-id" to "draft")))
        store.put("auth", model)

        runCurrent()
        assertIs<ProviderAuthStage.Finished>(model.state.value.stage)
        coVerify(exactly = 0) { session.authentication.signIn(any(), any(), isNull(), any(), any()) }
        coVerify(exactly = 0) { session.mock.saveProvider(any()) }
        coVerify(exactly = 0) { session.mock.selectProviderDefault(any()) }
    }

    @Test fun failedDefaultSelectionRetriesWithoutSavingCredentialsAgain() = test { store ->
        val initial = catalog(true)
        val connected = initial.copy(connectedDraftId = "draft")
        val configured = initial.copy(providers = initial.providers.map { provider ->
            if (provider.id == "added") provider.copy(configured = true,
                methods = provider.methods.map { it.copy(configured = true) }) else provider
        })
        val session = ProviderScenario().apply { state.value = providerFixtureState(connected) }
        coEvery { session.mock.saveProvider("draft") } coAnswers {
            session.state.value = providerFixtureState(configured)
            Result.Success(Unit)
        }
        coEvery { session.mock.selectProviderDefault("added") } returns Result.Failure(UiText.Literal("Could not save default"))
        val model = editor(session, store)
        runCurrent()
        model.setUseAsDefault(true)
        model.save()
        runCurrent()
        val afterFirstSave = assertIs<ProviderEditorUiState.Ready>(model.state.value)
        assertFalse(afterFirstSave.draftConnected)
        assertEquals(UiText.Literal("Could not save default"), afterFirstSave.error)

        coEvery { session.mock.selectProviderDefault("added") } returns Result.Success(Unit)
        model.save()
        runCurrent()
        assertIs<ProviderEditorUiState.Saved>(model.state.value)
        coVerify(exactly = 1) { session.mock.saveProvider("draft") }
        coVerify(exactly = 2) { session.mock.selectProviderDefault("added") }
    }

    @Test fun discardingDraftLeavesCredentialsAndDefaultUnsaved() = test { store ->
        val initial = catalog(true)
        val session = ProviderScenario().apply { state.value = providerFixtureState(initial.copy(connectedDraftId = "draft")) }
        coEvery { session.mock.discardProvider("draft") } coAnswers {
            session.state.value = providerFixtureState(initial)
            Result.Success(Unit)
        }
        val model = editor(session, store)
        runCurrent()
        model.discard()
        runCurrent()
        assertIs<ProviderEditorUiState.Discarded>(model.state.value)
        coVerify(exactly = 1) { session.mock.discardProvider("draft") }
        coVerify(exactly = 0) { session.mock.saveProvider(any()) }
        coVerify(exactly = 0) { session.mock.selectProviderDefault(any()) }
    }

    private fun editor(session: ProviderScenario, store: ViewModelStore) = ProviderEditorViewModel(
        session.mock, session.authentication, SavedStateHandle(mapOf("provider" to "added", "draft-id" to "draft")), mockAnalyticsTracker(),
    ).also { store.put("editor", it) }
}
