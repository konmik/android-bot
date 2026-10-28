package com.zoffl.mybot.ui.settings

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
    fun saveReleasesTheDraftAndPublishesSuccessAfterStorageCompletes() = runTest {
        val model = ScreenCredentialViewModel()
        val draft = ScreenCredentialDraft(CredentialKind.Pin, "1234".toCharArray())
        val completion = CompletableDeferred<Unit>()
        model.save(this, draft) { completion.await() }
        assertTrue(model.state.busy)
        runCurrent()
        completion.complete(Unit)
        runCurrent()
        assertFalse(model.state.busy)
        assertEquals("Screen credential saved.", model.state.message)
        assertArrayEquals(charArrayOf('\u0000', '\u0000', '\u0000', '\u0000'), draft.copyCharacters())
    }

    @Test
    fun aClosedEditorDoesNotStartStorageOrRetainTheDraft() = runTest {
        val model = ScreenCredentialViewModel()
        val draft = ScreenCredentialDraft(CredentialKind.Pin, "1234".toCharArray())
        val scope = CoroutineScope(coroutineContext + Job())
        scope.cancel()
        var writes = 0
        model.save(scope, draft) { writes++ }
        runCurrent()
        assertEquals(0, writes)
        assertFalse(model.state.busy)
        assertTrue(draft.copyCharacters().all { it == '\u0000' })
    }

    @Test
    fun cancellationReleasesTheDraftWithoutShowingSuccess() = runTest {
        val model = ScreenCredentialViewModel()
        val draft = ScreenCredentialDraft(CredentialKind.Password, "secret".toCharArray())
        val scope = CoroutineScope(coroutineContext + Job())
        model.save(scope, draft) { CompletableDeferred<Unit>().await() }
        runCurrent()
        scope.cancel()
        runCurrent()
        assertFalse(model.state.busy)
        assertEquals(null, model.state.message)
        assertTrue(draft.copyCharacters().all { it == '\u0000' })
    }
}
