package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.CredentialAttention
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.ScreenCredentialDraft
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.ui.settings.screencredential.ScreenCredentialViewModel
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScreenCredentialViewModelTest {
    @Before fun setUp() = Dispatchers.setMain(StandardTestDispatcher())
    @After fun tearDown() = Dispatchers.resetMain()

    private class CredentialScenario {
        val state = MutableStateFlow<CredentialStatus>(Readiness.NotSetUp)
        var saveAction: suspend (ScreenCredentialDraft) -> Result<Unit, String> = { Result.Success(Unit) }
        var removeAction: suspend () -> Result<Unit, String> = { Result.Success(Unit) }
        val mock = mockk<ScreenCredentials> {
            every { this@mockk.state } returns this@CredentialScenario.state
            coEvery { save(any()) } coAnswers { saveAction(firstArg()) }
            coEvery { remove() } coAnswers { removeAction() }
        }
    }

    @Test
    fun exposesCredentialStatusDirectlyFromComponent() = runTest {
        val credentials = CredentialScenario().apply { state.value = Readiness.Loading }
        val model = ScreenCredentialViewModel(credentials.mock)
        assertEquals(Readiness.Loading, model.state.value)
        credentials.state.value = Readiness.Ready(ScreenCredentialState(CredentialKind.None))
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), model.state.value)
        credentials.state.value = Readiness.Partial(CredentialAttention(CredentialKind.Password))
        assertEquals(Readiness.Partial(CredentialAttention(CredentialKind.Password)), model.state.value)
    }

    @Test
    fun saveReleasesTheDraftAndReturnsSuccessAfterStorageCompletes() = runTest {
        val credentials = CredentialScenario()
        val model = ScreenCredentialViewModel(credentials.mock)
        val draft = ScreenCredentialDraft(CredentialKind.Pin, "1234".toCharArray())
        val completion = CompletableDeferred<Unit>()
        credentials.saveAction = { completion.await(); Result.Success(Unit) }
        val saving = async { model.save(draft) }
        runCurrent()
        completion.complete(Unit)
        assertEquals("Screen credential saved.", saving.await().assertSuccess())
        assertArrayEquals(charArrayOf('\u0000', '\u0000', '\u0000', '\u0000'), draft.copyCharacters())
    }

    @Test
    fun cancellationReleasesTheDraft() = runTest {
        val credentials = CredentialScenario()
        val model = ScreenCredentialViewModel(credentials.mock)
        val draft = ScreenCredentialDraft(CredentialKind.Password, "secret".toCharArray())
        credentials.saveAction = { CompletableDeferred<Unit>().await(); Result.Success(Unit) }
        val saving = async { model.save(draft) }
        runCurrent()
        saving.cancel()
        runCurrent()
        assertTrue(draft.copyCharacters().all { it == '\u0000' })
    }

    @Test
    fun failedSavesReleaseTheDraftAndAllowAnotherAttempt() = runTest {
        for (throws in listOf(false, true)) {
            val credentials = CredentialScenario().apply {
                saveAction = { if (throws) throw IllegalStateException("Storage unavailable") else Result.Failure("Storage unavailable") }
            }
            val model = ScreenCredentialViewModel(credentials.mock)
            val draft = ScreenCredentialDraft(CredentialKind.Password, "secret".toCharArray())

            val error = model.save(draft).assertFailure()
            assertTrue(error.startsWith("Could not save."))
            assertTrue(draft.copyCharacters().all { it == '\u0000' })

            credentials.saveAction = { Result.Success(Unit) }
            assertEquals("Screen credential saved.", model.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess())
        }
    }

    @Test
    fun failedRemovalsReturnFailureAndAllowRetry() = runTest {
        for (throws in listOf(false, true)) {
            var removals = 0
            val credentials = CredentialScenario().apply {
                removeAction = { removals++; if (throws) throw IllegalStateException("Storage unavailable") else Result.Failure("Storage unavailable") }
            }
            val model = ScreenCredentialViewModel(credentials.mock)

            assertEquals("Could not remove the screen credential.", model.remove().assertFailure())

            credentials.removeAction = { removals++; Result.Success(Unit) }
            assertEquals("Screen credential removed.", model.remove().assertSuccess())
            assertEquals(2, removals)
        }
    }
}
