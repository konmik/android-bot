package com.zoffl.mybot.ui.settings

import io.mockk.mockk
import io.mockk.every
import io.mockk.coEvery

import com.zoffl.mybot.util.Result

import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.CredentialAttention
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.stateful.readiness.Readiness

import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.settings.ScreenCredentialDraft
import com.zoffl.mybot.ui.settings.screencredential.ScreenCredentialViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import org.junit.Before
import org.junit.After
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
import com.zoffl.mybot.stateful.settings.ScreenCredentialSettings
import kotlinx.coroutines.flow.MutableStateFlow

@OptIn(ExperimentalCoroutinesApi::class)
class ScreenCredentialViewModelTest {
    @Before fun setUp() = Dispatchers.setMain(StandardTestDispatcher())
    @After fun tearDown() = Dispatchers.resetMain()

    private class CredentialScenario {
        val state = MutableStateFlow<CredentialStatus>(Readiness.NotSetUp)
        var saveAction: suspend (ScreenCredentialDraft) -> Result<Unit, String> = { Result.Success(Unit) }
        var removeAction: suspend () -> Result<Unit, String> = { Result.Success(Unit) }
        val mock = mockk<ScreenCredentialSettings> {
            every { this@mockk.state } returns this@CredentialScenario.state
            coEvery { save(any()) } coAnswers { saveAction(firstArg()) }
            coEvery { remove() } coAnswers { removeAction() }
        }
    }

    @Test
    fun reopeningRestoresTheSavedNoCredentialChoice() = runTest {
        val credentials = CredentialScenario().apply { state.value = Readiness.Ready(ScreenCredentialState(CredentialKind.None)) }
        val model = ScreenCredentialViewModel(credentials.mock, backgroundScope)
        assertEquals(CredentialKind.None, model.state.value.kind)
    }

    @Test
    fun loadingTheSavedChoiceAfterOpeningUpdatesTheSelection() = runTest {
        val credentials = CredentialScenario().apply { state.value = Readiness.Loading }
        val model = ScreenCredentialViewModel(credentials.mock, backgroundScope)
        runCurrent()
        credentials.state.value = Readiness.Ready(ScreenCredentialState(CredentialKind.None))
        runCurrent()
        assertEquals(CredentialKind.None, model.state.value.kind)
    }

    @Test
    fun failedUnlockKeepsTheReportedPasswordKindWithoutAnActiveDraft() = runTest {
        val credentials = CredentialScenario().apply {
            state.value = Readiness.Ready(ScreenCredentialState(CredentialKind.Password))
        }
        val model = ScreenCredentialViewModel(credentials.mock, backgroundScope)
        runCurrent()

        credentials.state.value = Readiness.Partial(CredentialAttention(CredentialKind.Password))
        runCurrent()

        assertEquals(CredentialKind.Password, model.state.value.kind)
        assertEquals(credentials.state.value, model.state.value.credentialStatus)
    }

    @Test
    fun loadingTheSavedChoiceDoesNotReplaceAnExplicitSelection() = runTest {
        val credentials = CredentialScenario()
        val model = ScreenCredentialViewModel(credentials.mock, backgroundScope)
        model.selectKind(CredentialKind.Password)
        credentials.state.value = Readiness.Ready(ScreenCredentialState(CredentialKind.None))
        runCurrent()
        assertEquals(CredentialKind.Password, model.state.value.kind)
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), model.state.value.credentialStatus)
    }

    @Test
    fun loadingTheSavedChoiceDoesNotReplaceTheKindOfAnActiveDraft() = runTest {
        val credentials = CredentialScenario()
        val model = ScreenCredentialViewModel(credentials.mock, backgroundScope)
        model.beginEdit()
        credentials.state.value = Readiness.Ready(ScreenCredentialState(CredentialKind.None))
        runCurrent()
        assertEquals(CredentialKind.Pin, model.state.value.kind)
    }

    @Test
    fun saveReleasesTheDraftAndPublishesSuccessAfterStorageCompletes() = runTest {
        val credentials = CredentialScenario()
        val model = ScreenCredentialViewModel(credentials.mock, backgroundScope)
        val draft = ScreenCredentialDraft(CredentialKind.Pin, "1234".toCharArray())
        val completion = CompletableDeferred<Unit>()
        credentials.saveAction = { completion.await(); Result.Success(Unit) }
        model.save(draft)
        runCurrent()
        assertTrue(model.state.value.busy)
        completion.complete(Unit)
        runCurrent()
        assertFalse(model.state.value.busy)
        assertEquals("Screen credential saved.", model.state.value.message)
        assertArrayEquals(charArrayOf('\u0000', '\u0000', '\u0000', '\u0000'), draft.copyCharacters())
    }

    @Test
    fun aClosedEditorDoesNotStartStorageOrRetainTheDraft() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val credentials = CredentialScenario()
        val model = ScreenCredentialViewModel(credentials.mock, scope)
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
        val credentials = CredentialScenario()
        val model = ScreenCredentialViewModel(credentials.mock, scope)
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

    @Test
    fun failedSavesReleaseTheDraftAndAllowAnotherAttempt() = runTest {
        for (throws in listOf(false, true)) {
            val credentials = CredentialScenario().apply {
                saveAction = { if (throws) throw IllegalStateException("Storage unavailable") else Result.Failure("Storage unavailable") }
            }
            val model = ScreenCredentialViewModel(credentials.mock, backgroundScope)
            val draft = ScreenCredentialDraft(CredentialKind.Password, "secret".toCharArray())

            model.save(draft)
            runCurrent()

            assertFalse(model.state.value.busy)
            assertTrue(model.state.value.message.orEmpty().startsWith("Could not save."))
            assertTrue(draft.copyCharacters().all { it == '\u0000' })

            credentials.saveAction = { Result.Success(Unit) }
            model.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf()))
            runCurrent()

            assertEquals("Screen credential saved.", model.state.value.message)
            assertFalse(model.state.value.busy)
        }
    }

    @Test
    fun pendingSaveRejectsAnotherDraftAndRemoval() = runTest {
        val completion = CompletableDeferred<Unit>()
        var saves = 0
        var removals = 0
        val credentials = CredentialScenario().apply {
            saveAction = { saves++; completion.await(); Result.Success(Unit) }
            removeAction = { removals++; Result.Success(Unit) }
        }
        val model = ScreenCredentialViewModel(credentials.mock, backgroundScope)
        val first = ScreenCredentialDraft(CredentialKind.Pin, "1234".toCharArray())
        val second = ScreenCredentialDraft(CredentialKind.Pin, "5678".toCharArray())

        model.save(first)
        model.save(second)
        model.remove()
        runCurrent()

        assertTrue(model.state.value.busy)
        assertEquals(1, saves)
        assertEquals(0, removals)
        assertTrue(second.copyCharacters().all { it == '\u0000' })

        completion.complete(Unit)
        runCurrent()

        assertFalse(model.state.value.busy)
        assertTrue(first.copyCharacters().all { it == '\u0000' })
        assertEquals("Screen credential saved.", model.state.value.message)
    }

    @Test
    fun failedRemovalsAllowRetryWithoutReportingSuccess() = runTest {
        for (throws in listOf(false, true)) {
            var removals = 0
            val credentials = CredentialScenario().apply {
                removeAction = { removals++; if (throws) throw IllegalStateException("Storage unavailable") else Result.Failure("Storage unavailable") }
            }
            val model = ScreenCredentialViewModel(credentials.mock, backgroundScope)

            model.remove()
            runCurrent()

            assertFalse(model.state.value.busy)
            assertEquals("Could not remove the screen credential.", model.state.value.message)

            credentials.removeAction = { removals++; Result.Success(Unit) }
            model.remove()
            runCurrent()

            assertEquals(2, removals)
            assertEquals("Screen credential removed.", model.state.value.message)
            assertFalse(model.state.value.busy)
        }
    }

    @Test
    fun pendingRemovalRejectsRepeatedRemovalAndSaving() = runTest {
        val completion = CompletableDeferred<Unit>()
        var removals = 0
        var saves = 0
        val credentials = CredentialScenario().apply {
            removeAction = { removals++; completion.await(); Result.Success(Unit) }
            saveAction = { saves++; Result.Success(Unit) }
        }
        val model = ScreenCredentialViewModel(credentials.mock, backgroundScope)
        val draft = ScreenCredentialDraft(CredentialKind.Pin, "1234".toCharArray())

        model.remove()
        model.remove()
        model.save(draft)
        runCurrent()

        assertTrue(model.state.value.busy)
        assertEquals(1, removals)
        assertEquals(0, saves)
        assertTrue(draft.copyCharacters().all { it == '\u0000' })

        completion.complete(Unit)
        runCurrent()

        assertFalse(model.state.value.busy)
        assertEquals("Screen credential removed.", model.state.value.message)
    }

    @Test
    fun cancellingRemovalClearsBusyWithoutReportingSuccess() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val credentials = CredentialScenario().apply {
            removeAction = { CompletableDeferred<Unit>().await(); Result.Success(Unit) }
        }
        val model = ScreenCredentialViewModel(credentials.mock, scope)

        model.remove()
        runCurrent()
        assertTrue(model.state.value.busy)

        scope.cancel()
        runCurrent()

        assertFalse(model.state.value.busy)
        assertEquals(null, model.state.value.message)
    }

    @Test
    fun aClosedEditorDoesNotStartRemoval() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        var removals = 0
        val credentials = CredentialScenario().apply { removeAction = { removals++; Result.Success(Unit) } }
        val model = ScreenCredentialViewModel(credentials.mock, scope)
        scope.cancel()

        model.remove()
        runCurrent()

        assertEquals(0, removals)
        assertFalse(model.state.value.busy)
        assertEquals(null, model.state.value.message)
    }

    @Test
    fun resetRestoresTheSavedKindAndFollowsLaterSavedChanges() = runTest {
        val credentials = CredentialScenario().apply {
            state.value = Readiness.Ready(ScreenCredentialState(CredentialKind.Password))
            saveAction = { Result.Failure("Storage unavailable") }
        }
        val model = ScreenCredentialViewModel(credentials.mock, backgroundScope)
        assertEquals(CredentialKind.Password, model.state.value.kind)
        model.selectKind(CredentialKind.None)
        model.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf()))
        runCurrent()
        assertTrue(model.state.value.message != null)

        model.reset()
        runCurrent()

        assertEquals(CredentialKind.Password, model.state.value.kind)
        assertEquals(credentials.state.value, model.state.value.credentialStatus)
        assertEquals(null, model.state.value.message)

        credentials.state.value = Readiness.Ready(ScreenCredentialState(CredentialKind.None))
        runCurrent()
        assertEquals(CredentialKind.None, model.state.value.kind)
    }

    @Test
    fun resetUsesTheReportedKindOrThePinDefaultWhenTheCredentialIsNotReady() = runTest {
        val statuses: List<CredentialStatus> = listOf(Readiness.Loading, Readiness.NotSetUp, Readiness.Partial(CredentialAttention(CredentialKind.Password)))
        for (status in statuses) {
            val credentials = CredentialScenario()
            val model = ScreenCredentialViewModel(credentials.mock, backgroundScope)
            model.selectKind(CredentialKind.Password)
            credentials.state.value = status
            runCurrent()
            assertEquals(CredentialKind.Password, model.state.value.kind)
            assertEquals(status, model.state.value.credentialStatus)

            model.reset()
            runCurrent()

            val expected = when (status) {
                is Readiness.Partial -> status.state.kind ?: CredentialKind.Pin
                else -> CredentialKind.Pin
            }
            assertEquals(expected, model.state.value.kind)
            assertEquals(status, model.state.value.credentialStatus)
        }
    }
}
