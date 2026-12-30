package com.zoffl.android.bot.settings

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.gateway.settings.ReserveCredentialFailure
import com.zoffl.android.bot.gateway.settings.ReservedScreenCredential
import com.zoffl.android.bot.gateway.settings.ScreenCredentialAttempt
import com.zoffl.android.bot.gateway.settings.ScreenCredentialStore
import com.zoffl.android.bot.gateway.settings.ScreenStatus
import com.zoffl.android.bot.gateway.settings.StoredCredentialStatus
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.CredentialAttention
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScreenCredentialsUnitTest {
    private class Fixture {
        var stored: Triple<CredentialKind, String, ScreenCredentialAttempt>? = null
        var version = 0L
        var readError: String? = null
        var writeError: String? = null
        var deleteError: String? = null
        var saveError: String? = null
        var onUnlock: suspend (String, DisplayPolicy, CredentialKind, String) -> Result<Unit, DeviceError> = { _, _, _, _ -> Result.Success(Unit) }
        val hiddenApps = mockk<HiddenApps> {
            coEvery { unlockScreen(any(), any(), any(), any()) } coAnswers {
                onUnlock(firstArg(), secondArg(), thirdArg(), arg(3))
            }
        }
        val store = mockk<ScreenCredentialStore> {
            coEvery { readStatus() } coAnswers {
                readError?.let { return@coAnswers Result.Failure(it) }
                val value = stored ?: return@coAnswers Result.Success(null)
                Result.Success(StoredCredentialStatus(value.first, value.third))
            }
            coEvery { save(any(), any()) } coAnswers {
                saveError?.let { return@coAnswers Result.Failure(it) }
                writeError?.let { return@coAnswers Result.Failure(it) }
                stored = Triple(firstArg(), secondArg(), ScreenCredentialAttempt.Armed)
                version++
                Result.Success(Unit)
            }
            coEvery { delete() } coAnswers {
                deleteError?.let { return@coAnswers Result.Failure(it) }
                stored = null
                version++
                Result.Success(Unit)
            }
            coEvery { requireArmed() } coAnswers {
                if (readError != null) return@coAnswers Result.Failure(ReserveCredentialFailure.Damaged)
                val value = stored ?: return@coAnswers Result.Failure(ReserveCredentialFailure.Missing)
                if (value.third != ScreenCredentialAttempt.Armed) Result.Failure(ReserveCredentialFailure.NotArmed(value.first))
                else Result.Success(value.first)
            }
            coEvery { reserve() } coAnswers {
                if (readError != null) return@coAnswers Result.Failure(ReserveCredentialFailure.Damaged)
                val value = stored ?: return@coAnswers Result.Failure(ReserveCredentialFailure.Missing)
                if (value.third != ScreenCredentialAttempt.Armed) return@coAnswers Result.Failure(ReserveCredentialFailure.NotArmed(value.first))
                if (writeError != null) return@coAnswers Result.Failure(ReserveCredentialFailure.WriteFailed(value.first))
                stored = value.copy(third = ScreenCredentialAttempt.Reserved)
                Result.Success(ReservedScreenCredential(++version, value.first, value.second))
            }
            coEvery { confirm(any()) } coAnswers {
                val reserved = firstArg<ReservedScreenCredential>()
                if (version != reserved.version) return@coAnswers Result.Failure("The unlock attempt has no reservation.")
                writeError?.let { return@coAnswers Result.Failure(it) }
                stored = Triple(reserved.kind, reserved.secret, ScreenCredentialAttempt.Armed)
                version++
                Result.Success(Unit)
            }
        }
        var screenUnlocked = false
        val screen = mockk<ScreenStatus> { coEvery { unlocked() } coAnswers { Result.Success(screenUnlocked) } }
        val credentials = ScreenCredentials(store, hiddenApps, screen, mockDispatchers())
    }

    @Test
    fun initializeAndSaveAndRemoveUpdateReadinessState() = runTest {
        val fixture = Fixture()
        assertEquals(Readiness.Loading, fixture.credentials.state.value)
        fixture.credentials.initialize()
        assertEquals(Readiness.NotSetUp, fixture.credentials.state.value)

        fixture.credentials.save(CredentialKind.Pin, "528194").assertSuccess()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)), fixture.credentials.state.value)
        assertEquals(Triple(CredentialKind.Pin, "528194", ScreenCredentialAttempt.Armed), fixture.stored)

        fixture.credentials.remove().assertSuccess()
        assertEquals(Readiness.NotSetUp, fixture.credentials.state.value)
        assertEquals(null, fixture.stored)
    }

    @Test
    fun invalidDraftsAreRejectedAndZeroedWithoutMutatingState() = runTest {
        val fixture = Fixture()
        fixture.credentials.save(CredentialKind.None, "").assertSuccess()
        fixture.saveError = "The screen password contains unsupported characters."
        assertEquals("The screen password contains unsupported characters.", fixture.credentials.save(CredentialKind.Password, "pass1234").assertFailure())
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), fixture.credentials.state.value)
    }

    @Test
    fun confirmingWithoutReservationFailsAndConfirmedUnlockRearms() = runTest {
        val fixture = Fixture()
        fixture.credentials.save(CredentialKind.Password, "Private % 42").assertSuccess()
        fixture.store.confirm(ReservedScreenCredential(999L, CredentialKind.Password, "Private % 42")).assertFailure()

        var attempts = 0
        fixture.onUnlock = { owner, policy, kind, secret ->
            assertEquals("owner", owner)
            assertEquals(DisplayPolicy.PhysicalAllowed, policy)
            assertEquals(CredentialKind.Password, kind)
            assertEquals(ScreenCredentialAttempt.Reserved, fixture.stored?.third)
            assertEquals("Private % 42", secret)
            attempts++
            fixture.screenUnlocked = true
            Result.Success(Unit)
        }
        fixture.credentials.requireUnlocked("owner").assertSuccess()
        fixture.credentials.requireUnlocked("owner").assertSuccess()
        assertEquals(1, attempts)
        assertEquals(ScreenCredentialAttempt.Armed, fixture.stored?.third)
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Password)), fixture.credentials.state.value)
    }

    @Test
    fun unconfirmedOrCancelledUnlockRemainsReservedAndBlocksRemovalUntilFinished() = runTest {
        val fixture = Fixture()
        fixture.credentials.save(CredentialKind.Pin, "528194").assertSuccess()
        val entered = CompletableDeferred<Unit>()
        fixture.onUnlock = { _, _, _, _ ->
            entered.complete(Unit)
            CompletableDeferred<Unit>().await()
            Result.Success(Unit)
        }
        val attempt = launch { fixture.credentials.requireUnlocked("owner") }
        entered.await()
        val removal = async { fixture.credentials.remove().assertSuccess() }
        runCurrent()
        assertFalse(removal.isCompleted)

        attempt.cancelAndJoin()
        removal.await()
        assertEquals(Readiness.NotSetUp, fixture.credentials.state.value)

        fixture.credentials.save(CredentialKind.Pin, "528194").assertSuccess()
        fixture.onUnlock = { _, _, _, _ -> Result.Failure(DeviceError("adb_failed", "Failed")) }
        assertEquals("screen_unlock_failed", fixture.credentials.requireUnlocked("owner").assertFailure().code)
        assertEquals(ScreenCredentialAttempt.Reserved, fixture.stored?.third)
        assertEquals(Readiness.Partial(CredentialAttention(CredentialKind.Pin)), fixture.credentials.state.value)
        assertEquals("screen_unlock_required", fixture.credentials.requireUnlocked("owner").assertFailure().code)
    }

    @Test
    fun externallyRemovedOrReservedRecordFailsClosedEvenWhenCachedReady() = runTest {
        val fixture = Fixture()
        fixture.screenUnlocked = true
        fixture.credentials.save(CredentialKind.None, "").assertSuccess()
        fixture.stored = null
        assertEquals("screen_unlock_required", fixture.credentials.requireUnlocked("owner").assertFailure().code)
        assertEquals(Readiness.NotSetUp, fixture.credentials.state.value)

        fixture.screenUnlocked = false
        fixture.credentials.save(CredentialKind.None, "").assertSuccess()
        fixture.stored = Triple(CredentialKind.None, "", ScreenCredentialAttempt.Reserved)
        assertEquals("screen_unlock_required", fixture.credentials.requireUnlocked("owner").assertFailure().code)
        assertEquals(Readiness.Partial(CredentialAttention(CredentialKind.None)), fixture.credentials.state.value)
    }

    @Test
    fun timedOutSaveReturnsFailureInsteadOfCancellationException() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val stuck = CompletableDeferred<Unit>()
        val store = mockk<ScreenCredentialStore> {
            coEvery { save(any(), any()) } coAnswers {
                stuck.await()
                Result.Success(Unit)
            }
        }
        val credentials = ScreenCredentials(store, mockk(), mockk(), mockDispatchers(dispatcher))
        val saving = async { credentials.save(CredentialKind.Pin, "528194") }
        runCurrent()
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals("Could not save the screen credential.", saving.await().assertFailure())
        assertEquals(Readiness.Loading, credentials.state.value)
    }
}
