package com.zoffl.android.bot.ui.settings

import com.zoffl.android.bot.R
import com.zoffl.android.bot.fixtures.mockAnalyticsTracker
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.CredentialAttention
import com.zoffl.android.bot.stateful.settings.CredentialStatus
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import com.zoffl.android.bot.ui.settings.screencredential.ScreenCredentialUiState
import com.zoffl.android.bot.ui.settings.screencredential.ScreenCredentialViewModel
import com.zoffl.android.bot.util.Result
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        val model = ScreenCredentialViewModel(credentials.mock, mockAnalyticsTracker())
        assertEquals(ScreenCredentialUiState.Loading, model.state.value)
        credentials.state.value = Readiness.Ready(ScreenCredentialState(CredentialKind.None))
        runCurrent()
        assertEquals(
            ScreenCredentialUiState.Ready(
                defaultKind = CredentialKind.None,
                statusMessageRes = R.string.screen_credential_status_none_saved,
                canRemove = true,
            ),
            model.state.value,
        )
        credentials.state.value = Readiness.Partial(CredentialAttention(CredentialKind.Password))
        runCurrent()
        assertEquals(
            ScreenCredentialUiState.Ready(
                defaultKind = CredentialKind.Password,
                statusMessageRes = R.string.screen_credential_status_unconfirmed,
                canRemove = true,
            ),
            model.state.value,
        )
    }

    @Test
    fun saveCompletesOnlyAfterStorageCompletes() = runTest(dispatcher) {
        val credentials = CredentialScenario()
        val model = ScreenCredentialViewModel(credentials.mock, mockAnalyticsTracker())
        val completion = CompletableDeferred<Unit>()
        credentials.saveAction = { _, _ -> completion.await(); Result.Success(Unit) }
        val saving = async { model.save(CredentialKind.Pin, "1234") }
        runCurrent()
        assertFalse(saving.isCompleted)
        completion.complete(Unit)
        assertEquals(R.string.screen_credential_saved, saving.await().assertSuccess())
    }

    @Test
    fun failedSavesReturnFailureAndAllowAnotherAttempt() = runTest(dispatcher) {
        for (throws in listOf(false, true)) {
            val credentials = CredentialScenario().apply {
                saveAction = { _, _ -> if (throws) throw IllegalStateException("Storage unavailable") else Result.Failure("Storage unavailable") }
            }
            val model = ScreenCredentialViewModel(credentials.mock, mockAnalyticsTracker())
            assertEquals(R.string.screen_credential_error_save, model.save(CredentialKind.Password, "secret").assertFailure())

            credentials.saveAction = { _, _ -> Result.Success(Unit) }
            assertEquals(R.string.screen_credential_saved, model.save(CredentialKind.None, "").assertSuccess())
        }
    }

    @Test
    fun failedRemovalsReturnFailureAndAllowRetry() = runTest(dispatcher) {
        for (throws in listOf(false, true)) {
            var removals = 0
            val credentials = CredentialScenario().apply {
                state.value = Readiness.Ready(ScreenCredentialState(CredentialKind.Password))
                removeAction = { removals++; if (throws) throw IllegalStateException("Storage unavailable") else Result.Failure("Storage unavailable") }
            }
            val model = ScreenCredentialViewModel(credentials.mock, mockAnalyticsTracker())
            assertEquals(R.string.screen_credential_error_remove, model.remove().assertFailure())

            credentials.removeAction = { removals++; Result.Success(Unit) }
            assertEquals(R.string.screen_credential_removed, model.remove().assertSuccess())
            assertEquals(2, removals)
        }
    }
}
