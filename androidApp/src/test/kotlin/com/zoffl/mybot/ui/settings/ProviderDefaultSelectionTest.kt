package com.zoffl.mybot.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.fixtures.fixtureProviderAuth
import com.zoffl.mybot.gateway.settings.AndroidProviderInteraction
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.ui.settings.providereditor.ProviderEditorPhase
import com.zoffl.mybot.ui.settings.providereditor.ProviderEditorViewModel
import com.zoffl.mybot.ui.settings.providereditor.canSave
import com.zoffl.mybot.ui.settings.providereditor.selectable
import com.zoffl.mybot.gateway.settings.ProviderMethod
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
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
import org.junit.Assert.assertNotNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderDefaultSelectionTest {
    private val old = AvailableModel("old", "old-model", "Old model")
    private val added = AvailableModel("added", "new-model", "New model")

    private fun catalog(configured: Boolean) = ProviderCatalog(
        providers = listOf(ModelProvider("old", "Old", configured, emptyList(), null),
            ModelProvider("added", "Added", false, listOf(ProviderMethod("oauth", "Account", "", true)), null)),
        models = listOf(old, added), defaultModel = old.ref.takeIf { configured },
    )

    private fun test(action: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try { action(store) } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    @Test fun firstProviderIsRequiredAndLaterProviderChoiceSurvivesRecreation() = test { store ->
        val session = ProviderScenario().apply { state.value = providerFixtureState(catalog(false)) }
        val first = ProviderEditorViewModel(session.mock, session.authentication, SavedStateHandle(mapOf("provider" to "added")))
        store.put("first", first)
        runCurrent()
        assertTrue(first.state.value.firstProvider)
        assertTrue(first.state.value.useAsDefault)
        first.selectDefault(false)
        assertTrue(first.state.value.useAsDefault)

        session.state.value = providerFixtureState(catalog(true).copy(defaultModel = null))
        val saved = SavedStateHandle(mapOf("provider" to "added"))
        val later = ProviderEditorViewModel(session.mock, session.authentication, saved)
        store.put("later", later)
        runCurrent()
        assertFalse(later.state.value.firstProvider)
        assertFalse(later.state.value.useAsDefault)
        later.selectDefault(true)
        val restored = ProviderEditorViewModel(session.mock, session.authentication, saved)
        store.put("restored", restored)
        runCurrent()
        assertTrue(restored.state.value.useAsDefault)
    }

    @Test fun editorEnablesSaveOnlyForItsOwnConnection() = test { store ->
        val catalog = catalog(true)
        val session = ProviderScenario().apply { state.value = providerFixtureState(catalog) }
        val model = editor(session, store)
        runCurrent()
        assertFalse(model.state.value.canSave)
        model.save()
        runCurrent()
        assertEquals(ProviderEditorPhase.Editing, model.state.value.phase)

        val requests = mutableListOf<Pair<String, String>>()
        model.connect { method, draft -> requests.add(method to draft) }
        assertEquals(listOf("oauth" to "draft"), requests)
        session.state.value = providerFixtureState(catalog.copy(connectedDraftId = "other-draft"))
        runCurrent()
        assertFalse(model.state.value.canSave)
        session.state.value = providerFixtureState(catalog.copy(connectedDraftId = "draft"))
        runCurrent()
        assertTrue(model.state.value.draftConnected)
        assertTrue(model.state.value.canSave)
        assertTrue(model.state.value.selectable)
        assertFalse(model.state.value.useAsDefault)
    }

    @Test fun noninteractiveEditorRetriesAndWaitsForDefaultPersistence() = test { store ->
        val configured = catalog(true).copy(providers = catalog(true).providers.map { provider ->
            if (provider.id == "added") provider.copy(configured = true,
                methods = listOf(ProviderMethod("api_key", "Environment", "Configured", false, configured = true))) else provider
        })
        val session = ProviderScenario().apply { state.value = providerFixtureState(configured) }
        val model = ProviderEditorViewModel(session.mock, session.authentication, SavedStateHandle(mapOf("provider" to "added")))
        store.put("editor", model)
        runCurrent()
        model.selectDefault(true)
        coEvery { session.mock.selectProviderDefault("added") } returns Result.Failure("Could not save")
        model.save()
        runCurrent()
        assertEquals(ProviderEditorPhase.Editing, model.state.value.phase)
        assertEquals("Could not save", model.state.value.error)
        val persisted = CompletableDeferred<Unit>()
        coEvery { session.mock.selectProviderDefault("added") } coAnswers { persisted.await(); Result.Success(Unit) }
        model.save()
        runCurrent()
        model.selectDefault(false)
        model.save()
        var exits = 0
        model.requestBack { exits++ }
        assertEquals(0, exits)
        assertTrue(model.state.value.useAsDefault)
        assertEquals(ProviderEditorPhase.Saving, model.state.value.phase)
        persisted.complete(Unit)
        runCurrent()
        assertEquals(ProviderEditorPhase.Completed, model.state.value.phase)
        coVerify(exactly = 2) { assertNotNull(session.mock.selectProviderDefault("added")) }
    }

    @Test fun stagedAuthenticationCompletesWithoutChangingDefault() = test { store ->
        val session = ProviderScenario().apply { state.value = providerFixtureState(catalog(true)) }
        coEvery { session.authentication.signIn("added", "oauth", "draft") } coAnswers {
            session.state.value = providerFixtureState(catalog(true).copy(connectedDraftId = "draft"))
            Result.Success(Unit)
        }
        val model = fixtureProviderAuth(session.mock, session.authentication, mockk<AndroidProviderInteraction>(), "added", "oauth",
            savedState = SavedStateHandle(mapOf("draft-id" to "draft")))
        store.put("auth", model)

        model.signIn()
        runCurrent()
        assertTrue(model.state.value.finished)
        coVerify(exactly = 0) { assertNotNull(session.authentication.signIn(any(), any(), isNull())) }
        coVerify(exactly = 0) { assertNotNull(session.mock.saveProvider(any())) }
        coVerify(exactly = 0) { assertNotNull(session.mock.selectProviderDefault(any())) }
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
        coEvery { session.mock.selectProviderDefault("added") } returns Result.Failure("Could not save default")
        val model = editor(session, store)
        runCurrent()
        model.selectDefault(true)
        model.save()
        runCurrent()
        assertFalse(model.state.value.draftConnected)
        assertTrue(model.state.value.canSave)
        assertTrue(model.state.value.useAsDefault)
        assertEquals("Could not save default", model.state.value.error)

        coEvery { session.mock.selectProviderDefault("added") } returns Result.Success(Unit)
        model.save()
        runCurrent()
        assertEquals(ProviderEditorPhase.Completed, model.state.value.phase)
        coVerify(exactly = 1) { assertNotNull(session.mock.saveProvider("draft")) }
        coVerify(exactly = 2) { assertNotNull(session.mock.selectProviderDefault("added")) }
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
        model.selectDefault(true)
        var exited = false
        model.requestBack { exited = true }
        runCurrent()
        assertTrue(model.state.value.discard)
        assertFalse(exited)
        model.discard { exited = true }
        runCurrent()
        assertTrue(exited)
        coVerify(exactly = 1) { assertNotNull(session.mock.discardProvider("draft")) }
        coVerify(exactly = 0) { assertNotNull(session.mock.saveProvider(any())) }
        coVerify(exactly = 0) { assertNotNull(session.mock.selectProviderDefault(any())) }
    }

    private fun editor(session: ProviderScenario, store: ViewModelStore) = ProviderEditorViewModel(
        session.mock, session.authentication, SavedStateHandle(mapOf("provider" to "added", "authentication-method" to "oauth", "draft-id" to "draft")),
    ).also { store.put("editor", it) }
}
