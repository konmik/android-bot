package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.ui.settings.backupconnection.BackupConnectionViewModel
import com.zoffl.mybot.ui.settings.backupconnection.BackupField
import com.zoffl.mybot.ui.settings.providerauth.ProviderAuthViewModel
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
        val persistence = object : BackupConnectionStore {
            override suspend fun load(): Result<BackupConnection, String> {
                if (readFailure) throw IllegalStateException("Read unavailable")
                return Result.Success(saved)
            }
            override suspend fun save(value: BackupConnection): Result<Unit, String> {
                if (writeFailure) throw IllegalStateException("Write unavailable")
                written = value
                return Result.Success(Unit)
            }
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

    private class Interaction : ProviderInteraction {
        var copyAction: suspend (String) -> Unit = {}
        val opened = mutableListOf<String>()
        override fun openBrowser(url: String): Result<Unit, String> { opened.add(url); return Result.Success(Unit) }
        override suspend fun copy(text: String) = captureResult({ it.message.orEmpty() }) { copyAction(text) }
    }

    private fun test(action: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try { action(store) } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    @Test
    fun cancellingAnEditorKeepsTheConnectionAndConfirmChangesOnlyItsField() = test { store ->
        val saved = BackupConnection("original.example", "22", "user", "secret", "/backups")
        val persistence = object : BackupConnectionStore {
            override suspend fun load(): Result<BackupConnection, String> = Result.Success(saved)
            override suspend fun save(value: BackupConnection): Result<Unit, String> = Result.Success(Unit)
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
        val persistence = object : BackupConnectionStore {
            override suspend fun load(): Result<BackupConnection, String> = Result.Success(saved)
            override suspend fun save(value: BackupConnection): Result<Unit, String> { completion.await(); written = value; return Result.Success(Unit) }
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
        val persistence = object : BackupConnectionStore {
            override suspend fun load(): Result<BackupConnection, String> = if (fail) Result.Failure("Read failed") else Result.Success(saved)
            override suspend fun save(value: BackupConnection): Result<Unit, String> { writes++; return Result.Success(Unit) }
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
        val session = FakeProviderSession()
        val model = ProviderAuthViewModel(session, Interaction(), "test", "oauth")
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
        val session = FakeProviderSession()
        val model = ProviderAuthViewModel(session, Interaction(), "test", "oauth")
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
        val interaction = Interaction()
        val session = FakeProviderSession()
        val completion = CompletableDeferred<Unit>()
        interaction.copyAction = { completion.await() }
        val model = ProviderAuthViewModel(session, interaction, "test", "oauth")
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
        val session = FakeProviderSession().apply {
            loginAction = TestProviderLogin { _, _ -> try { Result.Success(completion.await()) } finally { cancelled = true } }
        }
        val model = ProviderAuthViewModel(session, Interaction(), "test", "oauth")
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
        val session = FakeProviderSession().apply { loginAction = TestProviderLogin { _, _ -> logins++; Result.Success(ProviderCatalog()) } }
        val model = ProviderAuthViewModel(session, Interaction(), "test", "oauth",
            savedState = SavedStateHandle(mapOf("started" to true)))
        store.put("auth", model); model.signIn(); runCurrent()
        assertEquals(0, logins)
        assertEquals("Sign-in was interrupted. Go back and try again.", model.state.value.error)
        assertFalse(model.state.value.finished)
    }

    @Test
    fun authenticationProgressDoesNotReopenTheSameBrowserUrl() = test { store ->
        val interaction = Interaction()
        val session = FakeProviderSession()
        val model = ProviderAuthViewModel(session, interaction, "test", "oauth")
        store.put("auth", model); model.signIn(); runCurrent()
        val first = ProviderAuthState(url = "https://first.example", eventType = "auth_url")
        session.auth.value = first; runCurrent()
        session.auth.value = first.copy(message = "Waiting"); runCurrent()
        assertEquals(listOf("https://first.example"), interaction.opened)
        session.auth.value = first.copy(url = "https://second.example"); runCurrent()
        assertEquals(listOf("https://first.example", "https://second.example"), interaction.opened)
    }
}
