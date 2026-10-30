package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.result.Result

import com.zoffl.mybot.ui.AppState
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.ui.AppStateService

import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.settings.ScreenCredentialDraft
import com.zoffl.mybot.ui.settings.screencredential.ScreenCredentialViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi
import com.zoffl.mybot.settings.ScreenCredentialSettings
import kotlinx.coroutines.flow.MutableStateFlow

@OptIn(ExperimentalCoroutinesApi::class)
class ScreenCredentialViewModelTest {
    private class Credentials : ScreenCredentialSettings {
        override val status = MutableStateFlow<CredentialStatus>(CredentialStatus.Missing)
        var saveAction: suspend (ScreenCredentialDraft) -> Result<Unit, String> = { Result.Success(Unit) }
        override suspend fun save(draft: ScreenCredentialDraft): Result<Unit, String> = saveAction(draft)
        override suspend fun remove(): Result<Unit, String> = Result.Success(Unit)
    }

    @Test
    fun reopeningRestoresTheSavedNoCredentialChoice() = runTest {
        val service = AppStateService(AppState(credentialStatus = CredentialStatus.Stored(CredentialKind.None)))
        val model = ScreenCredentialViewModel(service, Credentials(), backgroundScope)
        assertEquals(CredentialKind.None, model.state.value.kind)
    }

    @Test
    fun loadingTheSavedChoiceAfterOpeningUpdatesTheSelection() = runTest {
        val service = AppStateService(AppState(credentialStatus = CredentialStatus.Loading))
        val model = ScreenCredentialViewModel(service, Credentials(), backgroundScope)
        runCurrent()
        service.update { it.copy(credentialStatus = CredentialStatus.Stored(CredentialKind.None)) }
        runCurrent()
        assertEquals(CredentialKind.None, model.state.value.kind)
    }

    @Test
    fun loadingTheSavedChoiceDoesNotReplaceAnExplicitSelection() = runTest {
        val service = AppStateService()
        val model = ScreenCredentialViewModel(service, Credentials(), backgroundScope)
        model.selectKind(CredentialKind.Password)
        service.update { it.copy(credentialStatus = CredentialStatus.Stored(CredentialKind.None)) }
        runCurrent()
        assertEquals(CredentialKind.Password, model.state.value.kind)
        assertEquals(CredentialStatus.Stored(CredentialKind.None), model.state.value.credentialStatus)
    }

    @Test
    fun loadingTheSavedChoiceDoesNotReplaceTheKindOfAnActiveDraft() = runTest {
        val service = AppStateService()
        val model = ScreenCredentialViewModel(service, Credentials(), backgroundScope)
        model.beginEdit()
        service.update { it.copy(credentialStatus = CredentialStatus.Stored(CredentialKind.None)) }
        runCurrent()
        assertEquals(CredentialKind.Pin, model.state.value.kind)
    }

    @Test
    fun saveReleasesTheDraftAndPublishesSuccessAfterStorageCompletes() = runTest {
        val credentials = Credentials()
        val model = ScreenCredentialViewModel(AppStateService(), credentials, backgroundScope)
        val draft = ScreenCredentialDraft(CredentialKind.Pin, "1234".toCharArray())
        val completion = CompletableDeferred<Unit>()
        credentials.saveAction = { completion.await(); Result.Success(Unit) }
        model.save(draft)
        assertTrue(model.state.value.busy)
        runCurrent()
        completion.complete(Unit)
        runCurrent()
        assertFalse(model.state.value.busy)
        assertEquals("Screen credential saved.", model.state.value.message)
        assertArrayEquals(charArrayOf('\u0000', '\u0000', '\u0000', '\u0000'), draft.copyCharacters())
    }

    @Test
    fun aClosedEditorDoesNotStartStorageOrRetainTheDraft() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val credentials = Credentials()
        val model = ScreenCredentialViewModel(AppStateService(), credentials, scope)
        val draft = ScreenCredentialDraft(CredentialKind.Pin, "1234".toCharArray())
        scope.cancel()
        var writes = 0
        credentials.saveAction = { writes++; Result.Success(Unit) }
        model.save(draft)
        runCurrent()
        assertEquals(0, writes)
        assertFalse(model.state.value.busy)
        assertTrue(draft.copyCharacters().all { it == '\u0000' })
    }

    @Test
    fun cancellationReleasesTheDraftWithoutShowingSuccess() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val credentials = Credentials()
        val model = ScreenCredentialViewModel(AppStateService(), credentials, scope)
        val draft = ScreenCredentialDraft(CredentialKind.Password, "secret".toCharArray())
        credentials.saveAction = { CompletableDeferred<Unit>().await(); Result.Success(Unit) }
        model.save(draft)
        runCurrent()
        scope.cancel()
        runCurrent()
        assertFalse(model.state.value.busy)
        assertEquals(null, model.state.value.message)
        assertTrue(draft.copyCharacters().all { it == '\u0000' })
    }
}
