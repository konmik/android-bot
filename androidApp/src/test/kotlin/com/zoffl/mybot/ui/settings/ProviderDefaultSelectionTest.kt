package com.zoffl.mybot.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.fixtures.fixtureProviderAuth
import com.zoffl.mybot.gateway.settings.AndroidProviderInteraction
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.ui.settings.providerauth.ProviderDefaultSelection
import com.zoffl.mybot.ui.settings.providereditor.ProviderEditorPhase
import com.zoffl.mybot.ui.settings.providereditor.ProviderEditorViewModel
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
        val first = ProviderEditorViewModel(session.mock, SavedStateHandle(mapOf("provider" to "added", "method" to "oauth")))
        store.put("first", first)
        runCurrent()
        assertTrue(first.state.value.firstProvider)
        assertTrue(first.state.value.useAsDefault)
        first.selectDefault(false)
        assertTrue(first.state.value.useAsDefault)

        session.state.value = providerFixtureState(catalog(true).copy(defaultModel = null))
        val saved = SavedStateHandle(mapOf("provider" to "added", "method" to "oauth"))
        val later = ProviderEditorViewModel(session.mock, saved)
        store.put("later", later)
        runCurrent()
        assertFalse(later.state.value.firstProvider)
        assertFalse(later.state.value.useAsDefault)
        later.selectDefault(true)
        val restored = ProviderEditorViewModel(session.mock, saved)
        store.put("restored", restored)
        runCurrent()
        assertTrue(restored.state.value.useAsDefault)
    }

    @Test fun editorWaitsForSaveBeforeStartingAuthentication() = test { store ->
        val session = ProviderScenario().apply { state.value = providerFixtureState(catalog(true)) }
        val model = ProviderEditorViewModel(session.mock, SavedStateHandle(mapOf("provider" to "added", "method" to "oauth")))
        store.put("editor", model)
        runCurrent()
        assertEquals(ProviderEditorPhase.Editing, model.state.value.phase)
        coVerify(exactly = 0) { assertNotNull(session.mock.signIn(any(), any(), any())) }
        model.save()
        runCurrent()
        assertEquals(ProviderEditorPhase.Authenticate, model.state.value.phase)
        coVerify(exactly = 0) { assertNotNull(session.mock.selectProviderDefault(any())) }
    }

    @Test fun noninteractiveEditorRetriesAndWaitsForDefaultPersistence() = test { store ->
        val configured = catalog(true).copy(providers = catalog(true).providers.map { provider ->
            if (provider.id == "added") provider.copy(configured = true,
                methods = listOf(ProviderMethod("api_key", "Environment", "Configured", false))) else provider
        })
        val session = ProviderScenario().apply { state.value = providerFixtureState(configured) }
        val model = ProviderEditorViewModel(session.mock, SavedStateHandle(mapOf("provider" to "added", "method" to "api_key")))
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

    @Test fun firstProviderIsSelectedEvenWhenCallerLeavesChoiceOff() = test { store ->
        val session = ProviderScenario().apply {
            loadAction = { Result.Success(catalog(false)) }
            loginAction = { _, _ -> Result.Success(catalog(true)) }
        }
        coEvery { session.mock.selectProviderDefault("added") } returns Result.Success(Unit)
        val saved = SavedStateHandle(mapOf("use-as-default" to false))
        val model = fixtureProviderAuth(session.mock, mockk<AndroidProviderInteraction>(), "added", "oauth", savedState = saved)
        store.put("auth", model)
        model.signIn()
        runCurrent()
        coVerify(exactly = 1) { assertNotNull(session.mock.selectProviderDefault("added")) }
        assertTrue(model.state.value.finished)
    }

    @Test fun laterProviderOptOutPreservesExistingDefault() = test { store ->
        val session = ProviderScenario().apply {
            loadAction = { Result.Success(catalog(true)) }
            loginAction = { _, _ -> Result.Success(catalog(true)) }
        }
        val model = fixtureProviderAuth(session.mock, mockk<AndroidProviderInteraction>(), "added", "api_key",
            savedState = SavedStateHandle(mapOf("use-as-default" to false)))
        store.put("auth", model)
        model.signIn()
        runCurrent()
        coVerify(exactly = 0) { assertNotNull(session.mock.selectProviderDefault(any())) }
        when (val source = session.state.value) {
            is Readiness.Ready -> assertEquals(old.ref, source.state.catalog.defaultModel)
            else -> error("Expected the existing default to stay ready")
        }
        assertTrue(model.state.value.finished)
    }

    @Test fun laterProviderOptInSelectsTheNewDefaultBeforeCompleting() = test { store ->
        val session = ProviderScenario().apply {
            loadAction = { Result.Success(catalog(true)) }
            loginAction = { _, _ -> Result.Success(catalog(true)) }
        }
        coEvery { session.mock.selectProviderDefault("added") } coAnswers {
            session.state.value = providerFixtureState(catalog(true).copy(
                providers = catalog(true).providers.map { it.copy(configured = true) }, defaultModel = added.ref))
            Result.Success(Unit)
        }
        val model = fixtureProviderAuth(session.mock, mockk<AndroidProviderInteraction>(), "added", "api_key",
            savedState = SavedStateHandle(mapOf("use-as-default" to true)))
        store.put("auth", model)
        model.signIn()
        runCurrent()
        when (val source = session.state.value) {
            is Readiness.Ready -> assertEquals(added.ref, source.state.catalog.defaultModel)
            else -> error("Expected the new provider to become ready")
        }
        assertTrue(model.state.value.finished)
    }

    @Test fun failedDefaultSelectionRetriesWithoutAnotherLoginAndWaitsForPersistence() = test { store ->
        var logins = 0
        val session = ProviderScenario().apply {
            loadAction = { Result.Success(catalog(true)) }
            loginAction = { _, _ -> logins++; Result.Success(catalog(true)) }
        }
        val saved = SavedStateHandle(mapOf("use-as-default" to true))
        coEvery { session.mock.selectProviderDefault("added") } returns Result.Failure("Could not save")
        val model = fixtureProviderAuth(session.mock, mockk<AndroidProviderInteraction>(), "added", "oauth", savedState = saved)
        store.put("auth", model)
        model.signIn()
        runCurrent()
        assertFalse(model.state.value.finished)
        assertEquals(ProviderDefaultSelection.Failed, model.state.value.defaultSelection)
        assertEquals("Could not save", model.state.value.error)

        val persisted = CompletableDeferred<Unit>()
        coEvery { session.mock.selectProviderDefault("added") } coAnswers { persisted.await(); Result.Success(Unit) }
        val restored = fixtureProviderAuth(session.mock, mockk<AndroidProviderInteraction>(), "added", "oauth", savedState = saved)
        store.put("restored", restored)
        restored.signIn()
        runCurrent()
        assertFalse(restored.state.value.finished)
        assertEquals(ProviderDefaultSelection.Saving, restored.state.value.defaultSelection)
        persisted.complete(Unit)
        runCurrent()
        assertTrue(restored.state.value.finished)
        assertEquals(1, logins)
    }

    @Test fun rejectedAuthenticationDoesNotChangeDefault() = test { store ->
        val session = ProviderScenario().apply {
            loadAction = { Result.Success(catalog(false)) }
            loginAction = { _, _ -> Result.Failure("Rejected") }
        }
        val model = fixtureProviderAuth(session.mock, mockk<AndroidProviderInteraction>(), "added", "oauth",
            savedState = SavedStateHandle(mapOf("use-as-default" to true)))
        store.put("auth", model)
        model.signIn()
        runCurrent()
        coVerify(exactly = 0) { assertNotNull(session.mock.selectProviderDefault(any())) }
        assertFalse(model.state.value.finished)
    }
}
