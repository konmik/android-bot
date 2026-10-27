package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.ui.AppStateService
import androidx.lifecycle.ViewModelStore

import com.zoffl.mybot.settings.AuthPrompt
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.settings.ModelProvider
import com.zoffl.mybot.settings.ProviderAuthState
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderMethod
import com.zoffl.mybot.settings.ProviderQuery
import com.zoffl.mybot.ui.settings.backupconnection.BackupConnectionViewModel
import com.zoffl.mybot.ui.settings.backupconnection.BackupField
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.mybot.ui.settings.providerauth.ProviderInteraction
import com.zoffl.mybot.ui.settings.providerauth.ProviderAuthViewModel
import com.zoffl.mybot.ui.settings.providerselection.ProviderSelectionViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SettingsPageViewModelTest {
    private class Interaction : ProviderInteraction {
        var copyAction: suspend (String) -> Unit = {}
        val opened = mutableListOf<String>()
        override fun openBrowser(url: String) { opened.add(url) }
        override suspend fun copy(text: String) = copyAction(text)
    }

    @Test
    fun cancellingAnEditorKeepsTheConnectionAndConfirmChangesOnlyItsField() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val saved = BackupConnection("original.example", "22", "user", "secret", "/backups")
            val service = AppStateService(com.zoffl.mybot.ui.AppState(settings = SettingsUiState(backup = saved)))
            var changed = saved
            val model = BackupConnectionViewModel(service, { changed = it }, {}, {})
            store.put("backup-connection", model)
            model.edit(BackupField.Host)
            model.change("discarded.example")
            model.cancel()
            model.confirm()
            assertEquals(saved, changed)
            model.edit(BackupField.Host)
            model.change("replacement.example")
            model.confirm()
            assertEquals(saved.copy(host = "replacement.example"), changed)
            assertNull(model.state.value.editing)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun authenticationSelectionUsesTheCurrentPromptAndPublishesItsProviderName() = runTest {
        val service = AppStateService()
        val model = ProviderAuthViewModel(service, Interaction(), "test", backgroundScope)
        val option = com.zoffl.mybot.settings.AuthOption("choice", "Choice")
        val prompt = AuthPrompt("first", "select", "Choose", options = listOf(option))
        service.update { it.copy(providerAuth = ProviderAuthState(prompt = prompt),
            settingsCatalog = ProviderCatalog(providers = listOf(ModelProvider("test", "Test provider", false, emptyList(), null)))) }
        runCurrent()
        assertEquals("Test provider", model.state.value.providerName)
        val responses = mutableListOf<Pair<String, String>>()
        model.choose("first", "choice") { id, value -> responses.add(id to value) }
        service.update { it.copy(providerAuth = ProviderAuthState(prompt = prompt.copy(id = "second"))) }
        model.choose("first", "choice") { id, value -> responses.add(id to value) }
        model.choose("second", "missing") { id, value -> responses.add(id to value) }
        assertEquals(listOf("first" to "choice"), responses)
    }

    @Test
    fun anAuthenticationPromptNeverReusesAnotherPromptsResponse() = runTest {
        val service = AppStateService()
        val model = ProviderAuthViewModel(service, Interaction(), "test", backgroundScope)
        val first = ProviderAuthState(prompt = AuthPrompt("first", "secret", "Key"))
        val second = ProviderAuthState(prompt = AuthPrompt("second", "input", "Code"))
        service.update { it.copy(providerAuth = first) }
        runCurrent()
        model.editResponse("private-response")
        service.update { it.copy(providerAuth = second) }
        val responses = mutableListOf<Pair<String, String>>()
        model.respond { id, value -> responses.add(id to value) }
        assertEquals(listOf("second" to ""), responses)
        runCurrent()
        assertEquals("", model.state.value.response)
    }

    @Test
    fun anOldClipboardCompletionCannotMarkTheCurrentAuthenticationCodeAsCopied() = runTest {
        for (copyUrl in listOf(false, true)) {
            val interaction = Interaction()
            val service = AppStateService()
            val model = ProviderAuthViewModel(service, interaction, "test", backgroundScope)
            val first = ProviderAuthState(url = "https://first.example", userCode = "first-code")
            val second = ProviderAuthState(url = "https://second.example", userCode = "second-code")
            val copied = CompletableDeferred<Unit>()
            interaction.copyAction = { copied.await() }
            service.update { it.copy(providerAuth = first) }
            runCurrent()
            if (copyUrl) model.copyUrl(first.url!!)
            else model.copyCode(first.userCode!!)
            runCurrent()
            service.update { it.copy(providerAuth = second) }
            runCurrent()
            copied.complete(Unit)
            runCurrent()
            assertNull(model.state.value.copyStatus)
        }
    }

    @Test
    fun clipboardCopySurvivesItsCallersCancellationAndStopsWhenTheViewModelClears() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val interaction = Interaction()
            val service = AppStateService()
            val model = ProviderAuthViewModel(service, interaction, "test")
            store.put("auth", model)
            val copied = CompletableDeferred<Unit>()
            val values = mutableListOf<String>()
            interaction.copyAction = { values.add(it); copied.await() }
            service.update { it.copy(providerAuth = ProviderAuthState(url = "https://example.com", userCode = "test-code")) }
            runCurrent()
            val caller = launch {
                model.copyCode("test-code")
                awaitCancellation()
            }
            runCurrent()
            caller.cancel()
            copied.complete(Unit)
            runCurrent()
            assertEquals(listOf("test-code"), values)
            assertEquals("Code copied to clipboard", model.state.value.copyStatus)

            var cancelled = false
            interaction.copyAction = {
                try { awaitCancellation() } finally { cancelled = true }
            }
            model.copyUrl("https://example.com")
            runCurrent()
            store.clear()
            runCurrent()
            assertTrue(cancelled)
            assertEquals("Code copied to clipboard", model.state.value.copyStatus)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun providerSearchBuildsTheRequestedMethodAndFiltersDuplicateMatches() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val requests = mutableListOf<ProviderQuery>()
            val model = ProviderSelectionViewModel(AppStateService(), "oauth", requests::add)
            store.put("provider-selection", model)
            model.start()
            model.editSearch("account")
            model.start()
            assertEquals(listOf(ProviderQuery(method = "oauth"), ProviderQuery(providerSearch = "account", method = "oauth")), requests)
            assertEquals(ProviderQuery(providerSearch = "account", method = "oauth"), model.query())
            val api = ModelProvider("api", "API", false, listOf(ProviderMethod("api_key", "Key", "", false)), null)
            val oauth = ModelProvider("account", "Account", false, listOf(ProviderMethod("oauth", "Sign in", "", true)), null)
            val catalog = ProviderCatalog(providers = listOf(api, oauth), providerMatches = listOf("account", "api", "account", "missing"))
            assertEquals(listOf(oauth), model.providers(catalog))
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun modelScopeQueriesKeepSearchAndDoNotRestartWithComposition() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val requests = mutableListOf<Pair<String, String?>>()
            val model = DefaultModelViewModel(AppStateService()) { search, scope -> requests.add(search to scope) }
            store.put("default-model", model)
            model.start()
            model.editSearch("image model")
            model.query("scoped")
            model.start()
            assertEquals(listOf("" to null, "image model" to null, "image model" to "scoped"), requests)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
    @Test
    fun authenticationProgressDoesNotReopenTheSameBrowserUrl() = runTest {
        val interaction = Interaction()
        val service = AppStateService()
        ProviderAuthViewModel(service, interaction, "test", backgroundScope)
        val first = ProviderAuthState(url = "https://first.example", eventType = "auth_url")
        service.update { it.copy(providerAuth = first) }
        runCurrent()
        service.update { it.copy(providerAuth = first.copy(message = "Waiting")) }
        runCurrent()
        assertEquals(listOf("https://first.example"), interaction.opened)
        service.update { it.copy(providerAuth = first.copy(url = "https://second.example")) }
        runCurrent()
        assertEquals(listOf("https://first.example", "https://second.example"), interaction.opened)
    }

}
