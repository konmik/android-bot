package com.zoffl.mybot.ui.settings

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

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ScreenCredentialViewModelTest {
    @Test
    fun reopeningRestoresTheSavedNoCredentialChoice() = runTest {
        val service = AppStateService(AppState(credentialStatus = CredentialStatus.Stored(CredentialKind.None)))
        val model = ScreenCredentialViewModel(service, backgroundScope)
        assertEquals(CredentialKind.None, model.state.value.kind)
    }

    @Test
    fun loadingTheSavedChoiceAfterOpeningUpdatesTheSelection() = runTest {
        val service = AppStateService(AppState(credentialStatus = CredentialStatus.Loading))
        val model = ScreenCredentialViewModel(service, backgroundScope)
        runCurrent()
        service.update { it.copy(credentialStatus = CredentialStatus.Stored(CredentialKind.None)) }
        runCurrent()
        assertEquals(CredentialKind.None, model.state.value.kind)
    }

    @Test
    fun loadingTheSavedChoiceDoesNotReplaceAnExplicitSelection() = runTest {
        val service = AppStateService()
        val model = ScreenCredentialViewModel(service, backgroundScope)
        model.selectKind(CredentialKind.Password)
        service.update { it.copy(credentialStatus = CredentialStatus.Stored(CredentialKind.None)) }
        runCurrent()
        assertEquals(CredentialKind.Password, model.state.value.kind)
    }

    @Test
    fun loadingTheSavedChoiceDoesNotReplaceTheKindOfAnActiveDraft() = runTest {
        val service = AppStateService()
        val model = ScreenCredentialViewModel(service, backgroundScope)
        model.beginEdit()
        service.update { it.copy(credentialStatus = CredentialStatus.Stored(CredentialKind.None)) }
        runCurrent()
        assertEquals(CredentialKind.Pin, model.state.value.kind)
    }

    @Test
    fun saveReleasesTheDraftAndPublishesSuccessAfterStorageCompletes() = runTest {
        val model = ScreenCredentialViewModel(AppStateService(), backgroundScope)
        val draft = ScreenCredentialDraft(CredentialKind.Pin, "1234".toCharArray())
        val completion = CompletableDeferred<Unit>()
        model.save(draft) { completion.await() }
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
        val model = ScreenCredentialViewModel(AppStateService(), scope)
        val draft = ScreenCredentialDraft(CredentialKind.Pin, "1234".toCharArray())
        scope.cancel()
        var writes = 0
        model.save(draft) { writes++ }
        runCurrent()
        assertEquals(0, writes)
        assertFalse(model.state.value.busy)
        assertTrue(draft.copyCharacters().all { it == '\u0000' })
    }

    @Test
    fun cancellationReleasesTheDraftWithoutShowingSuccess() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val model = ScreenCredentialViewModel(AppStateService(), scope)
        val draft = ScreenCredentialDraft(CredentialKind.Password, "secret".toCharArray())
        model.save(draft) { CompletableDeferred<Unit>().await() }
        runCurrent()
        scope.cancel()
        runCurrent()
        assertFalse(model.state.value.busy)
        assertEquals(null, model.state.value.message)
        assertTrue(draft.copyCharacters().all { it == '\u0000' })
    }
}
