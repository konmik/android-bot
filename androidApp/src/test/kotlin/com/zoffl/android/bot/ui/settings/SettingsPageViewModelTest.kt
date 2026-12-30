package com.zoffl.android.bot.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.R
import com.zoffl.android.bot.fixtures.fixtureProviderAuth
import com.zoffl.android.bot.gateway.settings.AndroidBrowserLauncher
import com.zoffl.android.bot.gateway.settings.AndroidClipboard
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthOption
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.settings.BackupSettings
import com.zoffl.android.bot.stateful.settings.BackupSettingsState
import com.zoffl.android.bot.stateful.settings.ActiveAuthPrompt
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.ui.settings.backupconnection.BackupConnectionUiState
import com.zoffl.android.bot.ui.settings.backupconnection.BackupConnectionViewModel
import com.zoffl.android.bot.ui.settings.providerauth.ProviderAuthStage
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.captureResult
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsPageViewModelTest {
    @Test
    fun writeExceptionsReturnFailureAndAllowRetry() = test { store ->
        val saved = BackupConnection("original.example", "22", "user", "secret", "/backups")
        val updated = saved.copy(host = "replacement.example")
        var writeFailure = true
        var written: BackupConnection? = null
        val backupState = MutableStateFlow<BackupSettingsState>(BackupSettingsState.Unloaded)
        val persistence = mockk<BackupSettings> {
            every { state } returns backupState
            coEvery { load() } coAnswers {
                backupState.value = BackupSettingsState.Loaded(saved)
                Result.Success(saved)
            }
            coEvery { save(any()) } coAnswers {
                val value: BackupConnection = arg(0)
                if (writeFailure) throw IllegalStateException("Write unavailable")
                written = value
                backupState.value = BackupSettingsState.Loaded(value)
                Result.Success(Unit)
            }
        }
        val model = BackupConnectionViewModel(persistence)
        store.put("backup", model)
        runCurrent()
        assertEquals(saved, assertIs<BackupConnectionUiState.Loaded>(model.state.value).connection)
        assertEquals(R.string.backup_error_save, model.save(updated).assertFailure())
        assertNull(written)
        writeFailure = false
        assertEquals(updated, model.save(updated).assertSuccess())
        runCurrent()
        assertEquals(updated, written)
        assertEquals(updated, assertIs<BackupConnectionUiState.Loaded>(model.state.value).connection)
    }

    private class InteractionScenario {
        var copyAction: suspend (String) -> Unit = {}
        val opened = mutableListOf<String>()
        val browser = mockk<AndroidBrowserLauncher> {
            coEvery { openBrowser(any()) } coAnswers {
                opened.add(firstArg())
                Result.Success(Unit)
            }
        }
        val clipboard = mockk<AndroidClipboard> {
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
    fun backupSaveCompletesOnlyAfterStorageCompletes() = test { store ->
        val saved = BackupConnection("original.example", "22", "user", "secret", "/backups")
        val completion = CompletableDeferred<Unit>()
        var written: BackupConnection? = null
        val backupState = MutableStateFlow<BackupSettingsState>(BackupSettingsState.Unloaded)
        val persistence = mockk<BackupSettings> {
            every { state } returns backupState
            coEvery { load() } coAnswers {
                backupState.value = BackupSettingsState.Loaded(saved)
                Result.Success(saved)
            }
            coEvery { save(any()) } coAnswers {
                val value: BackupConnection = arg(0)
                completion.await()
                written = value
                backupState.value = BackupSettingsState.Loaded(value)
                Result.Success(Unit)
            }
        }
        val model = BackupConnectionViewModel(persistence)
        store.put("backup", model); runCurrent()
        val saving = async { model.save(saved) }
        runCurrent()
        assertFalse(saving.isCompleted)
        completion.complete(Unit)
        assertEquals(saved, saving.await().assertSuccess())
        assertEquals(saved, written)
    }

    @Test
    fun failedBackupReadsPublishErrorWithoutConnection() = test { store ->
        val backupState = MutableStateFlow<BackupSettingsState>(BackupSettingsState.Unloaded)
        val persistence = mockk<BackupSettings> {
            every { state } returns backupState
            coEvery { load() } coAnswers {
                backupState.value = BackupSettingsState.Failed(error = "Read failed")
                Result.Failure("Read failed")
            }
            coEvery { save(any()) } returns Result.Success(Unit)
        }
        val model = BackupConnectionViewModel(persistence)
        store.put("backup", model); runCurrent()
        assertNotNull(assertIs<BackupConnectionUiState.Failed>(model.state.value).errorRes)
    }

    @Test
    fun authenticationSelectionUsesOnlyItsCurrentPrompt() = test { store ->
        val session = ProviderScenario()
        val interaction = InteractionScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, interaction.browser, interaction.clipboard, "test", "oauth")
        store.put("auth", model); runCurrent()
        val option = AuthOption("choice", "Choice")
        val prompt = AuthPrompt.Select("Choose", options = listOf(option))
        session.auth.value = ProviderAuthState.Active(
            activePrompt = ActiveAuthPrompt("p1", prompt),
            sessionToken = session.activeSessionToken!!,
        ); runCurrent()
        model.choose("choice"); runCurrent()
        model.choose("choice")
        session.auth.value = ProviderAuthState.Active(
            activePrompt = ActiveAuthPrompt("p2", prompt.copy(message = "Second")),
            sessionToken = session.activeSessionToken!!,
        )
        model.choose("missing")
        assertEquals(listOf("choice"), session.responses)
    }

    @Test
    fun anAuthenticationPromptOnlyAcceptsResponsesOncePerPrompt() = test { store ->
        val session = ProviderScenario()
        val interaction = InteractionScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, interaction.browser, interaction.clipboard, "test", "oauth")
        store.put("auth", model); runCurrent()
        session.auth.value = ProviderAuthState.Active(
            activePrompt = ActiveAuthPrompt("p1", AuthPrompt.Input(AuthInputKind.Secret, "Key")),
            sessionToken = session.activeSessionToken!!,
        ); runCurrent()
        model.respond("private-response"); runCurrent()
        model.respond("duplicate-response"); runCurrent()
        assertEquals(listOf("private-response"), session.responses)
        session.auth.value = ProviderAuthState.Active(
            activePrompt = ActiveAuthPrompt("p2", AuthPrompt.Input(AuthInputKind.Text, "Code")),
            sessionToken = session.activeSessionToken!!,
        ); runCurrent()
        model.respond("code-value"); runCurrent()
        assertEquals(listOf("private-response", "code-value"), session.responses)
    }

    @Test
    fun authenticationSurvivesItsCallersCancellationAndCancelsWithItsEntry() = test { store ->
        val completion = CompletableDeferred<ProviderCatalog>()
        var cancelled = false
        val session = ProviderScenario().apply {
            loginAction = { _, _ -> try { Result.Success(completion.await()) } finally { cancelled = true } }
        }
        val interaction = InteractionScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, interaction.browser, interaction.clipboard, "test", "oauth")
        store.put("auth", model)
        val caller = launch { runCurrent(); awaitCancellation() }
        runCurrent(); caller.cancel(); runCurrent()
        assertFalse(cancelled)
        store.clear(); runCurrent()
        assertTrue(cancelled)
        assertFalse(model.state.value.stage is ProviderAuthStage.Finished)
    }

    @Test
    fun processRestoredAuthenticationDoesNotRestartAnAbandonedLogin() = test { store ->
        var logins = 0
        val session = ProviderScenario().apply { loginAction = { _, _ -> logins++; Result.Success(ProviderCatalog()) } }
        val interaction = InteractionScenario()
        val model = fixtureProviderAuth(
            session.mock,
            session.authentication,
            interaction.browser,
            interaction.clipboard,
            "test",
            "oauth",
            savedState = SavedStateHandle(mapOf("started" to true)),
        )
        store.put("auth", model); runCurrent()
        assertEquals(0, logins)
        assertEquals(UiText.Resource(R.string.provider_auth_interrupted), assertIs<ProviderAuthStage.Failed>(model.state.value.stage).error)
    }
}
