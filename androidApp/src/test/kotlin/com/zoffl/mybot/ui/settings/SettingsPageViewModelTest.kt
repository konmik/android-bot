package com.zoffl.mybot.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.fixtures.fixtureProviderAuth
import com.zoffl.mybot.gateway.settings.AndroidProviderInteraction
import com.zoffl.mybot.gateway.settings.AuthOption
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.ui.settings.backupconnection.BackupConnectionViewModel
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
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
        val persistence = mockk<BackupSettings> {
            coEvery { load() } returns Result.Success(saved)
            coEvery { save(any()) } coAnswers {
                val value: BackupConnection = arg(0)
                if (writeFailure) throw IllegalStateException("Write unavailable")
                written = value
                Result.Success(Unit)
            }
        }
        val model = BackupConnectionViewModel(persistence)
        store.put("backup", model)
        runCurrent()
        assertEquals(saved, model.state.value.connection)
        assertEquals("Could not save the backup settings. Try again.", model.save(updated).assertFailure())
        assertNull(written)
        writeFailure = false
        assertEquals(updated, model.save(updated).assertSuccess())
        assertEquals(updated, written)
        assertEquals(updated, model.state.value.connection)
    }

    private class InteractionScenario {
        var copyAction: suspend (String) -> Unit = {}
        val opened = mutableListOf<String>()
        val mock = mockk<AndroidProviderInteraction> {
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
    fun backupSaveCompletesOnlyAfterStorageCompletes() = test { store ->
        val saved = BackupConnection("original.example", "22", "user", "secret", "/backups")
        val completion = CompletableDeferred<Unit>()
        var written: BackupConnection? = null
        val persistence = mockk<BackupSettings> {
            coEvery { load() } coAnswers { Result.Success(saved) }
            coEvery { save(any()) } coAnswers {
                val value: BackupConnection = arg(0)
                completion.await()
                written = value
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
        val persistence = mockk<BackupSettings> {
            coEvery { load() } returns Result.Failure("Read failed")
            coEvery { save(any()) } returns Result.Success(Unit)
        }
        val model = BackupConnectionViewModel(persistence)
        store.put("backup", model); runCurrent()
        assertNull(model.state.value.connection)
        assertFalse(model.state.value.loading)
        assertNotNull(model.state.value.error)
    }

    @Test
    fun authenticationSelectionUsesOnlyItsCurrentPrompt() = test { store ->
        val session = ProviderScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, InteractionScenario().mock, "test", "oauth")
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
    fun anAuthenticationPromptOnlyAcceptsResponsesForItsOwnId() = test { store ->
        val session = ProviderScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, InteractionScenario().mock, "test", "oauth")
        store.put("auth", model); model.signIn(); runCurrent()
        session.auth.value = ProviderAuthState(prompt = AuthPrompt("first", "secret", "Key")); runCurrent()
        session.auth.value = ProviderAuthState(prompt = AuthPrompt("second", "input", "Code")); runCurrent()
        model.respond("first", "private-response")
        assertTrue(session.responses.isEmpty())
        model.respond("second", "code-value"); runCurrent()
        assertEquals(listOf("second" to "code-value"), session.responses)
    }

    @Test
    fun authenticationSurvivesItsCallersCancellationAndCancelsWithItsEntry() = test { store ->
        val completion = CompletableDeferred<ProviderCatalog>()
        var cancelled = false
        val session = ProviderScenario().apply {
            loginAction = { _, _ -> try { Result.Success(completion.await()) } finally { cancelled = true } }
        }
        val model = fixtureProviderAuth(session.mock, session.authentication, InteractionScenario().mock, "test", "oauth")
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
        val model = fixtureProviderAuth(
            session.mock,
            session.authentication,
            InteractionScenario().mock,
            "test",
            "oauth",
            savedState = SavedStateHandle(mapOf("started" to true)),
        )
        store.put("auth", model); model.signIn(); runCurrent()
        assertEquals(0, logins)
        assertEquals("Sign-in was interrupted. Go back and try again.", model.state.value.error)
        assertFalse(model.state.value.finished)
    }
}
