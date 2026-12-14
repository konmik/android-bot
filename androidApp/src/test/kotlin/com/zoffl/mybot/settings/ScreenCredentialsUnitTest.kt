package com.zoffl.mybot.settings

import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.gateway.settings.ScreenCredentialAttempt
import com.zoffl.mybot.gateway.settings.ScreenCredentialRecord
import com.zoffl.mybot.gateway.settings.ScreenCredentialStore
import com.zoffl.mybot.gateway.settings.ScreenStatus
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbConnectionState
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.CredentialAttention
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.settings.ScreenCredentialDraft
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.util.Result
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
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScreenCredentialsUnitTest {
    private class Fixture {
        var stored: Triple<CredentialKind, String, ScreenCredentialAttempt>? = null
        var readError: String? = null
        var writeError: String? = null
        var deleteError: String? = null
        var keyboardError: String? = null
        val store = mockk<ScreenCredentialStore> {
            coEvery { validateKeyboardInput(any()) } coAnswers {
                keyboardError?.let { Result.Failure(it) } ?: Result.Success(Unit)
            }
            coEvery { read() } coAnswers {
                readError?.let { return@coAnswers Result.Failure(it) }
                val value = stored ?: return@coAnswers Result.Success(null)
                Result.Success(ScreenCredentialRecord(value.first, value.second.toCharArray(), value.third))
            }
            coEvery { write(any()) } coAnswers {
                writeError?.let { return@coAnswers Result.Failure(it) }
                val record = firstArg<ScreenCredentialRecord>()
                stored = Triple(record.kind, record.secret.concatToString(), record.attempt)
                Result.Success(Unit)
            }
            coEvery { delete() } coAnswers {
                deleteError?.let { return@coAnswers Result.Failure(it) }
                stored = null
                Result.Success(Unit)
            }
        }
        val credentials = ScreenCredentials(store)

        fun deviceControl(screen: ScreenStatus, hiddenApps: HiddenApps, dispatcher: CoroutineDispatcher): AndroidDeviceControl {
            val connection = mockk<AdbConnection> { every { state } returns MutableStateFlow(AdbConnectionState(connected = true)).asStateFlow() }
            val setup = mockk<AndroidAdbSetup> { every { state } returns MutableStateFlow(AdbSetupState()).asStateFlow() }
            return AndroidDeviceControl(connection, setup, hiddenApps, mockk(), credentials, screen, dispatcher)
        }
    }

    @Test
    fun initializeAndSaveAndRemoveUpdateReadinessState() = runTest {
        val fixture = Fixture()
        assertEquals(Readiness.Loading, fixture.credentials.state.value)
        fixture.credentials.initialize()
        assertEquals(Readiness.NotSetUp, fixture.credentials.state.value)

        val draft = ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())
        fixture.credentials.save(draft).assertSuccess()
        assertTrue(draft.copyCharacters().all { it == '\u0000' })
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)), fixture.credentials.state.value)
        assertEquals(Triple(CredentialKind.Pin, "528194", ScreenCredentialAttempt.Armed), fixture.stored)

        fixture.credentials.remove().assertSuccess()
        assertEquals(Readiness.NotSetUp, fixture.credentials.state.value)
        assertEquals(null, fixture.stored)
    }

    @Test
    fun invalidDraftsAreRejectedAndZeroedWithoutMutatingState() = runTest {
        val fixture = Fixture()
        fixture.credentials.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        fixture.keyboardError = "The screen password contains unsupported characters."
        val draft = ScreenCredentialDraft(CredentialKind.Password, "pass1234".toCharArray())
        assertEquals("The screen password contains unsupported characters.", fixture.credentials.save(draft).assertFailure())
        assertTrue(draft.copyCharacters().all { it == '\u0000' })
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), fixture.credentials.state.value)
    }

    @Test
    fun confirmingWithoutReservationFailsAndConfirmedUnlockRearms() = runTest {
        val fixture = Fixture()
        fixture.credentials.save(ScreenCredentialDraft(CredentialKind.Password, "Private % 42".toCharArray())).assertSuccess()
        fixture.credentials.confirmUnlock().assertFailure()

        var awake = false
        var attempts = 0
        val unlocker = fixture.deviceControl(
            mockk<ScreenStatus> { every { unlocked() } answers { awake } },
            mockk<HiddenApps> {
                coEvery { unlockScreen("owner", DisplayPolicy.PhysicalAllowed, CredentialKind.Password, any()) } coAnswers {
                    assertEquals(ScreenCredentialAttempt.Reserved, fixture.stored?.third)
                    assertEquals("Private % 42", arg<CharArray>(3).concatToString())
                    attempts++
                    awake = true
                    Result.Success(Unit)
                }
            },
            StandardTestDispatcher(testScheduler),
        )
        unlocker.requireUnlocked("owner").assertSuccess()
        unlocker.requireUnlocked("owner").assertSuccess()
        assertEquals(1, attempts)
        assertEquals(ScreenCredentialAttempt.Armed, fixture.stored?.third)
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Password)), fixture.credentials.state.value)
    }

    @Test
    fun unconfirmedOrCancelledUnlockRemainsReservedAndBlocksRemovalUntilFinished() = runTest {
        val fixture = Fixture()
        fixture.credentials.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        val entered = CompletableDeferred<Unit>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val unlocker = fixture.deviceControl(
            mockk<ScreenStatus> { every { unlocked() } returns false },
            mockk<HiddenApps> {
                coEvery { unlockScreen(any(), any(), any(), any()) } coAnswers {
                    entered.complete(Unit)
                    CompletableDeferred<Unit>().await()
                    Result.Success(Unit)
                }
            },
            dispatcher,
        )
        val attempt = launch { unlocker.requireUnlocked("owner") }
        entered.await()
        val removal = async { fixture.credentials.remove().assertSuccess() }
        runCurrent()
        assertFalse(removal.isCompleted)

        attempt.cancelAndJoin()
        removal.await()
        assertEquals(Readiness.NotSetUp, fixture.credentials.state.value)

        fixture.credentials.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        val failingUnlocker = fixture.deviceControl(
            mockk<ScreenStatus> { every { unlocked() } returns false },
            mockk<HiddenApps> {
                coEvery { unlockScreen(any(), any(), any(), any()) } returns Result.Failure(DeviceError("adb_failed", "Failed"))
            },
            dispatcher,
        )
        assertEquals("screen_unlock_failed", failingUnlocker.requireUnlocked("owner").assertFailure().code)
        assertEquals(ScreenCredentialAttempt.Reserved, fixture.stored?.third)
        assertEquals(Readiness.Partial(CredentialAttention(CredentialKind.Pin)), fixture.credentials.state.value)
        assertEquals("screen_unlock_required", failingUnlocker.requireUnlocked("owner").assertFailure().code)
    }

    @Test
    fun externallyRemovedOrReservedRecordFailsClosedEvenWhenCachedReady() = runTest {
        val fixture = Fixture()
        fixture.credentials.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        fixture.stored = null
        assertEquals("screen_unlock_required", fixture.credentials.requireReady().assertFailure().code)
        assertEquals(Readiness.Partial(CredentialAttention()), fixture.credentials.state.value)

        fixture.credentials.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        fixture.stored = Triple(CredentialKind.None, "", ScreenCredentialAttempt.Reserved)
        assertEquals("screen_unlock_required", fixture.credentials.reserveUnlock().assertFailure().code)
        assertEquals(Readiness.Partial(CredentialAttention(CredentialKind.None)), fixture.credentials.state.value)
    }
}
