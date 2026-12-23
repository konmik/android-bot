package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.CredentialKind
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.CredentialAttention
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.ui.settings.screencredential.ScreenCredentialAction
import com.zoffl.mybot.ui.settings.screencredential.ScreenCredentialUiState
import com.zoffl.mybot.ui.settings.screencredential.ScreenCredentialViewModel
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScreenCredentialViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private class CredentialScenario {
        val state = MutableStateFlow<CredentialStatus>(Readiness.NotSetUp)
        var saveAction: suspend (CredentialKind, String) -> Result<Unit, String> = { _, _ -> Result.Success(Unit) }
        var removeAction: suspend () -> Result<Unit, String> = { Result.Success(Unit) }
        val mock = mockk<ScreenCredentials> {
            every { this@mockk.state } returns this@CredentialScenario.state
            coEvery { initialize() } returns Unit
            coEvery { save(any(), any()) } coAnswers { saveAction(firstArg(), secondArg()) }
            coEvery { remove() } coAnswers { removeAction() }
        }
    }

    @Test
    fun exposesCredentialStatusDirectlyFromComponent() = runTest(dispatcher) {
        val credentials = CredentialScenario().apply { state.value = Readiness.Loading }
        val model = ScreenCredentialViewModel(credentials.mock)
        assertEquals(ScreenCredentialUiState.Loading, model.state.value)
        credentials.state.value = Readiness.Ready(ScreenCredentialState(CredentialKind.None))
        runCurrent()
        assertEquals(
            ScreenCredentialUiState.Ready(
                selectedKind = CredentialKind.None,
                statusMessageRes = R.string.screen_credential_status_none_saved,
                canRemove = true,
            ),
            model.state.value,
        )
        credentials.state.value = Readiness.Partial(CredentialAttention(CredentialKind.Password))
        runCurrent()
        assertEquals(
            ScreenCredentialUiState.Ready(
                selectedKind = CredentialKind.None,
                statusMessageRes = R.string.screen_credential_status_unconfirmed,
                canRemove = true,
            ),
            model.state.value,
        )
    }

    @Test
    fun saveTracksProgressAndPublishesSuccessAfterStorageCompletes() = runTest(dispatcher) {
        val credentials = CredentialScenario()
        val model = ScreenCredentialViewModel(credentials.mock)
        val completion = CompletableDeferred<Unit>()
        credentials.saveAction = { _, _ -> completion.await(); Result.Success(Unit) }
        model.save("1234")
        val saving = model.state.value as ScreenCredentialUiState.Ready
        assertEquals(ScreenCredentialAction.Saving, saving.activeAction)
        assertEquals(null, saving.feedbackMessageRes)
        completion.complete(Unit)
        runCurrent()
        val finished = model.state.value as ScreenCredentialUiState.Ready
        assertEquals(null, finished.activeAction)
        assertEquals(R.string.screen_credential_saved, finished.feedbackMessageRes)
    }

    @Test
    fun failedSavesPublishFailureAndAllowAnotherAttempt() = runTest(dispatcher) {
        for (throws in listOf(false, true)) {
            val credentials = CredentialScenario().apply {
                saveAction = { _, _ -> if (throws) throw IllegalStateException("Storage unavailable") else Result.Failure("Storage unavailable") }
            }
            val model = ScreenCredentialViewModel(credentials.mock)
            model.selectKind(CredentialKind.Password)
            model.save("secret")
            runCurrent()
            val failed = model.state.value as ScreenCredentialUiState.Ready
            assertEquals(R.string.screen_credential_error_save, failed.feedbackMessageRes)
            assertEquals(null, failed.activeAction)

            credentials.saveAction = { _, _ -> Result.Success(Unit) }
            model.selectKind(CredentialKind.None)
            model.save("")
            runCurrent()
            val succeeded = model.state.value as ScreenCredentialUiState.Ready
            assertEquals(R.string.screen_credential_saved, succeeded.feedbackMessageRes)
        }
    }

    @Test
    fun failedRemovalsPublishFailureAndAllowRetry() = runTest(dispatcher) {
        for (throws in listOf(false, true)) {
            var removals = 0
            val credentials = CredentialScenario().apply {
                state.value = Readiness.Ready(ScreenCredentialState(CredentialKind.Password))
                removeAction = { removals++; if (throws) throw IllegalStateException("Storage unavailable") else Result.Failure("Storage unavailable") }
            }
            val model = ScreenCredentialViewModel(credentials.mock)
            model.remove()
            runCurrent()
            val failed = model.state.value as ScreenCredentialUiState.Ready
            assertEquals(R.string.screen_credential_error_remove, failed.feedbackMessageRes)

            credentials.removeAction = { removals++; Result.Success(Unit) }
            model.remove()
            runCurrent()
            val succeeded = model.state.value as ScreenCredentialUiState.Ready
            assertEquals(R.string.screen_credential_removed, succeeded.feedbackMessageRes)
            assertEquals(CredentialKind.Pin, succeeded.selectedKind)
            assertEquals(2, removals)
        }
    }
}
