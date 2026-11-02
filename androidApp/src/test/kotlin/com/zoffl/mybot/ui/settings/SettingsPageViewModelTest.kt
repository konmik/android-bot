package com.zoffl.mybot.ui.settings

import io.mockk.mockk
import io.mockk.every
import io.mockk.coEvery

import com.zoffl.mybot.fixtures.fixtureProviderAuth
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.ui.settings.backupconnection.BackupConnectionViewModel
import com.zoffl.mybot.ui.settings.backupconnection.BackupField
import com.zoffl.mybot.gateway.settings.ProviderInteraction
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import com.zoffl.mybot.gateway.settings.AuthOption
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.BackupConnectionStore
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderCatalog

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsPageViewModelTest {
    @Test
    fun storageExceptionsKeepTheBackupDraftRecoverableForRetry() = test { store ->
        val saved = BackupConnection("original.example", "22", "user", "secret", "/backups")
        var readFailure = true
        var writeFailure = true
        var written: BackupConnection? = null
        val persistence = mockk<BackupConnectionStore> {
            coEvery { load() } coAnswers {  if (readFailure) throw IllegalStateException("Read unavailable")
                return@coAnswers Result.Success(saved) }
            coEvery { save(any()) } coAnswers { val value: BackupConnection = arg(0); if (writeFailure) throw IllegalStateException("Write unavailable")
                written = value
                return@coAnswers Result.Success(Unit) }
        }
        val model = BackupConnectionViewModel(persistence)
        store.put("backup", model)
        runCurrent()
        assertFalse(model.state.value.loading)
        assertNull(model.state.value.draft)
        assertEquals("Could not load the backup settings.", model.state.value.error)
        readFailure = false
        model.load()
        runCurrent()
        model.edit(BackupField.Host)
        model.change("replacement.example")
        model.confirm()
        model.save()
        runCurrent()
        assertFalse(model.state.value.saving)
        assertFalse(model.state.value.saved)
        assertEquals(saved.copy(host = "replacement.example"), model.state.value.draft)
        assertEquals("Could not save the backup settings. Try again.", model.state.value.error)
        assertNull(written)
        writeFailure = false
        model.save()
        runCurrent()
        assertTrue(model.state.value.saved)
        assertFalse(model.state.value.saving)
        assertNull(model.state.value.error)
        assertEquals(saved.copy(host = "replacement.example"), written)
    }

    private class InteractionScenario {
        var copyAction: suspend (String) -> Unit = {}
        val opened = mutableListOf<String>()
        val mock = mockk<ProviderInteraction> {
            every { openBrowser(any()) } answers {
                opened.add(firstArg())
                Result.Success(Unit)
            }
            coEvery { copy(any()) } coAnswers {
                captureResult({ it.message.orEmpty() }) { copyAction(firstArg()) }
            }
        }
    }

    private fun test(action: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try { action(store) } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    @Test
    fun cancellingAnEditorKeepsTheConnectionAndConfirmChangesOnlyItsField() = test { store ->
        val saved = BackupConnection("original.example", "22", "user", "secret", "/backups")
        val persistence = mockk<BackupConnectionStore> {
            coEvery { load() } coAnswers {  Result.Success(saved) }
            coEvery { save(any()) } coAnswers { val value: BackupConnection = arg(0); Result.Success(Unit) }
        }
        val model = BackupConnectionViewModel(persistence)
        store.put("backup", model); runCurrent()
        model.edit(BackupField.Host); model.change("discarded.example"); model.cancel(); model.confirm()
        assertEquals(saved, model.state.value.draft)
        model.edit(BackupField.Host); model.change("replacement.example"); model.confirm()
        assertEquals(saved.copy(host = "replacement.example"), model.state.value.draft)
        assertNull(model.state.value.editing)
        val second = BackupConnectionViewModel(persistence)
        store.put("second", second); runCurrent()
        assertEquals(saved, second.state.value.draft)
    }

    @Test
    fun backupSavePublishesCompletionOnlyAfterItsOwnStorageCompletes() = test { store ->
        val saved = BackupConnection("original.example", "22", "user", "secret", "/backups")
        val completion = CompletableDeferred<Unit>()
        var written: BackupConnection? = null
        val persistence = mockk<BackupConnectionStore> {
            coEvery { load() } coAnswers {  Result.Success(saved) }
            coEvery { save(any()) } coAnswers { val value: BackupConnection = arg(0); completion.await(); written = value; return@coAnswers Result.Success(Unit) }
        }
        val model = BackupConnectionViewModel(persistence)
        store.put("backup", model); runCurrent()
        model.save(); runCurrent()
        assertTrue(model.state.value.saving); assertFalse(model.state.value.saved)
        completion.complete(Unit); runCurrent()
        assertEquals(saved, written); assertTrue(model.state.value.saved); assertFalse(model.state.value.saving)
    }

    @Test
    fun failedBackupReadsCannotExposeOrSaveAnEmptyDraftAndCanBeRetried() = test { store ->
        var fail = true
        var writes = 0
        val saved = BackupConnection("original.example", "22", "user", "secret", "/backups")
        val persistence = mockk<BackupConnectionStore> {
            coEvery { load() } coAnswers {  if (fail) Result.Failure("Read failed") else Result.Success(saved) }
            coEvery { save(any()) } coAnswers { val value: BackupConnection = arg(0); writes++; return@coAnswers Result.Success(Unit) }
        }
        val model = BackupConnectionViewModel(persistence)
        store.put("backup", model); runCurrent()
        assertNull(model.state.value.draft)
        assertFalse(model.state.value.loading)
        assertNotNull(model.state.value.error)
        model.edit(BackupField.Host); model.save(); runCurrent()
        assertNull(model.state.value.editing)
        assertEquals(0, writes)
        fail = false
        model.load(); runCurrent()
        assertEquals(saved, model.state.value.draft)
        assertNull(model.state.value.error)
    }

    @Test
    fun authenticationSelectionUsesOnlyItsCurrentPrompt() = test { store ->
        val session = ProviderScenario()
        val model = fixtureProviderAuth(session.mock, InteractionScenario().mock, "test", "oauth")
        store.put("auth", model); model.signIn(); runCurrent()
        val option = AuthOption("choice", "Choice")
        val prompt = AuthPrompt("first", "select", "Choose", options = listOf(option))
        session.auth.value = ProviderAuthState(prompt = prompt); runCurrent()
        model.choose("first", "choice"); runCurrent()
        session.auth.value = ProviderAuthState(prompt = prompt.copy(id = "second"))
        model.choose("first", "choice"); model.choose("second", "missing")
        assertEquals(listOf("first" to "choice"), session.responses)
    }

    @Test
    fun anAuthenticationPromptNeverReusesAnotherPromptsResponse() = test { store ->
        val session = ProviderScenario()
        val model = fixtureProviderAuth(session.mock, InteractionScenario().mock, "test", "oauth")
        store.put("auth", model); model.signIn(); runCurrent()
        session.auth.value = ProviderAuthState(prompt = AuthPrompt("first", "secret", "Key")); runCurrent()
        model.editResponse("private-response")
        session.auth.value = ProviderAuthState(prompt = AuthPrompt("second", "input", "Code")); runCurrent()
        model.respond(); runCurrent()
        assertEquals(listOf("second" to ""), session.responses)
        runCurrent(); assertEquals("", model.state.value.response)
    }

    @Test
    fun anOldClipboardCompletionCannotMarkTheCurrentAuthenticationCodeAsCopied() = test { store ->
        val interaction = InteractionScenario()
        val session = ProviderScenario()
        val completion = CompletableDeferred<Unit>()
        interaction.copyAction = { completion.await() }
        val model = fixtureProviderAuth(session.mock, interaction.mock, "test", "oauth")
        store.put("auth", model); model.signIn(); runCurrent()
        session.auth.value = ProviderAuthState(url = "https://first.example", userCode = "first"); runCurrent()
        model.copyCode("first"); runCurrent()
        session.auth.value = ProviderAuthState(url = "https://second.example", userCode = "second"); runCurrent()
        completion.complete(Unit); runCurrent()
        assertNull(model.state.value.copyStatus)
    }

    @Test
    fun authenticationSurvivesItsCallersCancellationAndCancelsWithItsEntry() = test { store ->
        val completion = CompletableDeferred<ProviderCatalog>()
        var cancelled = false
        val session = ProviderScenario().apply {
            loginAction = { _, _ -> try { Result.Success(completion.await()) } finally { cancelled = true } }
        }
        val model = fixtureProviderAuth(session.mock, InteractionScenario().mock, "test", "oauth")
        store.put("auth", model); model.signIn()
        val caller = launch { runCurrent(); awaitCancellation() }
        runCurrent(); caller.cancel(); runCurrent()
        assertFalse(cancelled)
        store.clear(); runCurrent()
        assertTrue(cancelled)
        assertFalse(model.state.value.finished)
    }

    @Test
    fun processRestoredAuthenticationDoesNotRestartAnAbandonedLogin() = test { store ->
        var logins = 0
        val session = ProviderScenario().apply { loginAction = { _, _ -> logins++; Result.Success(ProviderCatalog()) } }
        val model = fixtureProviderAuth(session.mock, InteractionScenario().mock, "test", "oauth",
            savedState = SavedStateHandle(mapOf("started" to true)))
        store.put("auth", model); model.signIn(); runCurrent()
        assertEquals(0, logins)
        assertEquals("Sign-in was interrupted. Go back and try again.", model.state.value.error)
        assertFalse(model.state.value.finished)
    }

    @Test
    fun authenticationProgressDoesNotReopenTheSameBrowserUrl() = test { store ->
        val interaction = InteractionScenario()
        val session = ProviderScenario()
        val model = fixtureProviderAuth(session.mock, interaction.mock, "test", "oauth")
        store.put("auth", model); model.signIn(); runCurrent()
        val first = ProviderAuthState(url = "https://first.example", eventType = "auth_url")
        session.auth.value = first; runCurrent()
        session.auth.value = first.copy(message = "Waiting"); runCurrent()
        assertEquals(listOf("https://first.example"), interaction.opened)
        session.auth.value = first.copy(url = "https://second.example"); runCurrent()
        assertEquals(listOf("https://first.example", "https://second.example"), interaction.opened)
    }
}
