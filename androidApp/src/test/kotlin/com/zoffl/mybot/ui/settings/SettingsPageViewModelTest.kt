package com.zoffl.mybot.ui.settings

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
import com.zoffl.mybot.ui.settings.providerauth.ProviderAuthViewModel
import com.zoffl.mybot.ui.settings.providerselection.ProviderSelectionViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SettingsPageViewModelTest {
    @Test
    fun cancellingAnEditorKeepsTheConnectionAndConfirmChangesOnlyItsField() {
        val saved = BackupConnection("original.example", "22", "user", "secret", "/backups")
        val model = BackupConnectionViewModel()
        var changed = saved
        model.edit(BackupField.Host, saved)
        model.change("discarded.example")
        model.cancel()
        model.confirm(saved) { changed = it }
        assertEquals(saved, changed)
        model.edit(BackupField.Host, saved)
        model.change("replacement.example")
        model.confirm(saved) { changed = it }
        assertEquals(saved.copy(host = "replacement.example"), changed)
        assertNull(model.editing)
    }

    @Test
    fun anAuthenticationPromptNeverReusesAnotherPromptsResponse() {
        val model = ProviderAuthViewModel()
        val first = ProviderAuthState(prompt = AuthPrompt("first", "secret", "Key"))
        val second = ProviderAuthState(prompt = AuthPrompt("second", "input", "Code"))
        model.bind(first)
        model.editResponse("first", "private-response")
        assertEquals("", model.response("second"))
        model.bind(second)
        assertEquals("", model.response("second"))
        assertEquals("", model.state.response)
    }

    @Test
    fun anOldClipboardCompletionCannotMarkTheCurrentAuthenticationCodeAsCopied() = runTest {
        for (copyUrl in listOf(false, true)) {
            val model = ProviderAuthViewModel()
            val first = ProviderAuthState(url = "https://first.example", userCode = "first-code")
            val second = ProviderAuthState(url = "https://second.example", userCode = "second-code")
            val copied = CompletableDeferred<Unit>()
            model.bind(first)
            val operation = launch {
                if (copyUrl) model.copyUrl(first.url!!) { copied.await() }
                else model.copyCode(first.userCode!!) { copied.await() }
            }
            runCurrent()
            model.bind(second)
            copied.complete(Unit)
            operation.join()
            assertNull(model.copyStatus(second))
        }
    }

    @Test
    fun providerSearchBuildsTheRequestedMethodAndFiltersDuplicateMatches() {
        val model = ProviderSelectionViewModel("oauth")
        model.editSearch("account")
        assertEquals(ProviderQuery(providerSearch = "account", method = "oauth"), model.query())
        val api = ModelProvider("api", "API", false, listOf(ProviderMethod("api_key", "Key", "", false)), null)
        val oauth = ModelProvider("account", "Account", false, listOf(ProviderMethod("oauth", "Sign in", "", true)), null)
        val catalog = ProviderCatalog(providers = listOf(api, oauth), providerMatches = listOf("account", "api", "account", "missing"))
        assertEquals(listOf(oauth), model.providers(catalog))
        model.reset()
        assertEquals("", model.search)
    }

    @Test
    fun modelScopeQueriesKeepTheCurrentSearchAndResetWhenThePageLeaves() {
        val model = DefaultModelViewModel()
        model.editSearch("image model")
        var request: Pair<String, String?>? = null
        model.query("scoped") { search, scope -> request = search to scope }
        assertEquals("image model" to "scoped", request)
        model.reset()
        assertEquals("", model.search)
    }
}
