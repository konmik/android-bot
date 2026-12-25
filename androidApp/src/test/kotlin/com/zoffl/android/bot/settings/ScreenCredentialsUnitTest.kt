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
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceControlLeases
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.CredentialAttention
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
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

        fun deviceControl(dispatcher: CoroutineDispatcher): AndroidDeviceControl {
            val connection = mockk<AdbConnection> { every { state } returns MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected()).asStateFlow() }
            val setup = mockk<AndroidAdbSetup> { every { state } returns MutableStateFlow(AdbSetupState()).asStateFlow() }
            val dispatchers = mockDispatchers(dispatcher)
            return AndroidDeviceControl(connection, setup, hiddenApps, mockk(), mockk(), credentials, DeviceControlLeases(dispatchers), dispatchers)
        }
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
        val unlocker = fixture.deviceControl(StandardTestDispatcher(testScheduler))
        unlocker.requireUnlocked("owner").assertSuccess()
        unlocker.requireUnlocked("owner").assertSuccess()
        assertEquals(1, attempts)
        assertEquals(ScreenCredentialAttempt.Armed, fixture.stored?.third)
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Password)), fixture.credentials.state.value)
    }

    @Test
    fun unconfirmedOrCancelledUnlockRemainsReservedAndBlocksRemovalUntilFinished() = runTest {
        val fixture = Fixture()
        fixture.credentials.save(CredentialKind.Pin, "528194").assertSuccess()
        val entered = CompletableDeferred<Unit>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        fixture.onUnlock = { _, _, _, _ ->
            entered.complete(Unit)
            CompletableDeferred<Unit>().await()
            Result.Success(Unit)
        }
        val unlocker = fixture.deviceControl(dispatcher)
        val attempt = launch { unlocker.requireUnlocked("owner") }
        entered.await()
        val removal = async { fixture.credentials.remove().assertSuccess() }
        runCurrent()
        assertFalse(removal.isCompleted)

        attempt.cancelAndJoin()
        removal.await()
        assertEquals(Readiness.NotSetUp, fixture.credentials.state.value)

        fixture.credentials.save(CredentialKind.Pin, "528194").assertSuccess()
        fixture.onUnlock = { _, _, _, _ -> Result.Failure(DeviceError("adb_failed", "Failed")) }
        val failingUnlocker = fixture.deviceControl(dispatcher)
        assertEquals("screen_unlock_failed", failingUnlocker.requireUnlocked("owner").assertFailure().code)
        assertEquals(ScreenCredentialAttempt.Reserved, fixture.stored?.third)
        assertEquals(Readiness.Partial(CredentialAttention(CredentialKind.Pin)), fixture.credentials.state.value)
        assertEquals("screen_unlock_required", failingUnlocker.requireUnlocked("owner").assertFailure().code)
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
}
