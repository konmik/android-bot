package com.zoffl.android.bot.settings

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.content.Context

import com.zoffl.android.bot.gateway.settings.ScreenStatus

import com.zoffl.android.bot.gateway.device.HiddenApps
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import com.zoffl.android.bot.stateful.settings.CredentialAttention
import kotlinx.coroutines.Dispatchers

import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.result.assertFailure
import java.io.File
import java.security.KeyStore
import java.nio.ByteBuffer
import javax.crypto.Cipher
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import android.util.AtomicFile
import android.view.KeyCharacterMap
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.gateway.settings.ReservedScreenCredential
import com.zoffl.android.bot.gateway.settings.ScreenCredentialAttempt
import com.zoffl.android.bot.gateway.settings.ScreenCredentialStore
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceControlLeases
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.zoffl.android.bot.stateful.settings.ScreenCredentials

class ScreenCredentialsTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "screen-credential-test-${UUID.randomUUID()}"
    private val context = mockk<Context> {
        every { noBackupFilesDir } returns File(app.noBackupFilesDir, name).apply { mkdirs() }
        every { packageName } returns "${app.packageName}.$name"
    }
    private val file get() = File(context.noBackupFilesDir, "screen-credential")

    private fun backing() = ScreenCredentialStore(context, mockDispatchers(Dispatchers.IO))
    private fun credentials(
        hiddenApps: HiddenApps = mockk(),
        store: ScreenCredentialStore = backing(),
        screen: ScreenStatus = mockk { coEvery { unlocked() } returns Result.Success(false) },
    ) = ScreenCredentials(store, hiddenApps, screen, mockDispatchers())

    private fun unlocker(credentials: ScreenCredentials, unlock: HiddenApps): AndroidDeviceControl {
        val connection = mockk<AdbConnection> { every { state } returns MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected()).asStateFlow() }
        val setup = mockk<AndroidAdbSetup> { every { state } returns MutableStateFlow(AdbSetupState()).asStateFlow() }
        val dispatchers = mockDispatchers(Dispatchers.IO)
        return AndroidDeviceControl(connection, setup, unlock, mockk(), mockk(), credentials, DeviceControlLeases(dispatchers), dispatchers)
    }

    @After
    fun clean() {
        AtomicFile(file).delete()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("${context.packageName}.screen-credential") }
    }

    @Test
    fun noCredentialReplacesTheSecretSurvivesReopeningAndCanBeRemoved() = runBlocking {
        val store = credentials()
        store.save(CredentialKind.Pin, "528194").assertSuccess()
        store.save(CredentialKind.None, "").assertSuccess()
        val reopenedStore = backing()
        val reopened = credentials(store = reopenedStore)
        reopened.initialize()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), reopened.state.value)
        val reserved = reopenedStore.reserve().assertSuccess()
        assertEquals(CredentialKind.None, reserved.kind)
        assertTrue(reserved.secret.isEmpty())
        reopenedStore.confirm(reserved).assertSuccess()
        reopened.save(CredentialKind.Password, "Private % 42").assertSuccess()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Password)), reopened.state.value)
        reopened.save(CredentialKind.None, "").assertSuccess()
        reopened.remove().assertSuccess()
        val removed = credentials()
        removed.initialize()
        assertEquals(Readiness.NotSetUp, removed.state.value)
        assertFalse(file.exists())
    }

    @Test
    fun noCredentialRejectsSecretsAndPinAndPasswordStillRequireThem() = runBlocking {
        val store = credentials()
        store.save(CredentialKind.None, "").assertSuccess()
        for ((kind, secret) in listOf(CredentialKind.None to "1234", CredentialKind.Pin to "", CredentialKind.Password to "")) {
            store.save(kind, secret).assertFailure()
            assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), store.state.value)
        }
        val reopened = credentials()
        reopened.initialize()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), reopened.state.value)
    }

    @Test
    fun confirmingRequiresASuccessfulReservation() = runBlocking {
        val backing = backing()
        val store = credentials(store = backing)
        store.save(CredentialKind.None, "").assertSuccess()
        backing.confirm(ReservedScreenCredential(0L, CredentialKind.None, "")).assertFailure()
        val reserved = backing.reserve().assertSuccess()
        backing.confirm(reserved).assertSuccess()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), store.state.value)
    }

    @Test
    fun noCredentialUnlockWakesWithoutSecretAndConfirmedUseCanRepeat() = runBlocking {
        var awake = false
        var attempts = 0
        val unlock = mockk<HiddenApps> {
            coEvery { this@mockk.unlockScreen(any(), any(), any(), any()) } coAnswers {
                val kind = thirdArg<CredentialKind>()
                val secret = arg<String>(3)
                assertEquals(CredentialKind.None, kind)
                assertTrue(secret.isEmpty())
                attempts++
                awake = true
                Result.Success(Unit)
            }
        }
        val screen = mockk<ScreenStatus> { coEvery { this@mockk.unlocked() } answers { Result.Success(awake) } }
        val store = credentials(unlock, screen = screen)
        store.save(CredentialKind.None, "").assertSuccess()
        val unlocker = unlocker(store, unlock = unlock)
        repeat(2) { awake = false; unlocker.requireUnlocked("test").assertSuccess() }
        unlocker.requireUnlocked("test").assertSuccess()
        assertEquals(2, attempts)
        val reopened = credentials()
        reopened.initialize()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), reopened.state.value)
    }

    @Test
    fun noCredentialCannotBypassAnUnconfirmedUnlock() = runBlocking {
        var attempts = 0
        val unlock = mockk<HiddenApps> {
            coEvery { this@mockk.unlockScreen(any(), any(), any(), any()) } coAnswers {
                attempts++
                Result.Success(Unit)
            }
        }
        val screen = mockk<ScreenStatus> { coEvery { this@mockk.unlocked() } answers { Result.Success(false) } }
        val store = credentials(unlock, screen = screen)
        store.save(CredentialKind.None, "").assertSuccess()
        val unlocker = unlocker(store, unlock = unlock)
        repeat(2) { assertFailure { unlocker.requireUnlocked("test") } }
        assertEquals(1, attempts)
        val reopened = credentials()
        reopened.initialize()
        assertEquals(Readiness.Partial(CredentialAttention(CredentialKind.None)), reopened.state.value)
    }

    @Test
    fun encryptedReplacementRoundTripAndRemoval() = runBlocking {
        val store = credentials()
        assertEquals(Readiness.Loading, store.state.value)
        store.initialize()
        assertEquals(Readiness.NotSetUp, store.state.value)
        val value = "Private % 42"
        store.save(CredentialKind.Password, value).assertSuccess()
        val first = file.readBytes()
        assertFalse(first.toString(Charsets.UTF_8).contains(value))
        assertFalse(first.toString(Charsets.UTF_16BE).contains(value))
        val key = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey("${context.packageName}.screen-credential", null)
        assertNull(key.encoded)
        val reopened = credentials()
        reopened.initialize()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Password)), reopened.state.value)
        store.save(CredentialKind.Password, value).assertSuccess()
        assertFalse(first.contentEquals(file.readBytes()))
        store.remove().assertSuccess()
        assertEquals(Readiness.NotSetUp, store.state.value)
        assertFalse(file.exists())
    }

    @Test
    fun uncertainAttemptIsReservedBeforeSubmissionAndCannotRetryAfterRestart() = runBlocking {
        var attempts = 0
        val unlock = mockk<HiddenApps> {
            coEvery { this@mockk.unlockScreen(any(), any(), any(), any()) } coAnswers {
                attempts++
                val reopened = credentials()
                reopened.initialize()
                assertTrue(reopened.state.value is Readiness.Partial)
                Result.Failure(DeviceError("transport_lost", "transport lost"))
            }
        }
        val store = credentials(unlock, screen = mockk { coEvery { this@mockk.unlocked() } answers { Result.Success(false) } })
        val unlocker = unlocker(store, unlock = unlock)
        store.save(CredentialKind.Pin, "528194").assertSuccess()
        repeat(2) { assertFailure { unlocker.requireUnlocked("test") } }
        val reopenedUnlock = mockk<HiddenApps> {
            coEvery { this@mockk.unlockScreen(any(), any(), any(), any()) } coAnswers {
                attempts++
                Result.Success(Unit)
            }
        }
        val reopened = credentials(reopenedUnlock, screen = mockk { coEvery { this@mockk.unlocked() } answers { Result.Success(false) } })
        val reopenedUnlocker = unlocker(reopened, unlock = reopenedUnlock)
        assertFailure { reopenedUnlocker.requireUnlocked("test") }
        assertEquals(1, attempts)
        assertTrue(reopened.state.value is Readiness.Partial)
    }

    @Test
    fun confirmedUnlockRearmsAndReplacementIsExplicitRecovery() = runBlocking {
        var awake = false
        var attempts = 0
        val unlock = mockk<HiddenApps> {
            coEvery { this@mockk.unlockScreen(any(), any(), any(), any()) } coAnswers {
                val kind = thirdArg<CredentialKind>()
                val secret = arg<String>(3)
                assertEquals(CredentialKind.Password, kind)
                assertEquals("Private % 42", secret)
                attempts++
                awake = true
                Result.Success(Unit)
            }
        }
        val store = credentials(unlock, screen = mockk { coEvery { this@mockk.unlocked() } answers { Result.Success(awake) } })
        val unlocker = unlocker(store, unlock = unlock)
        store.save(CredentialKind.Password, "Private % 42").assertSuccess()
        repeat(2) { awake = false; unlocker.requireUnlocked("test").assertSuccess() }
        assertEquals(2, attempts)
        unlocker.requireUnlocked("test").assertSuccess()
        assertEquals(2, attempts)
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Password)), store.state.value)
        val reopened = credentials()
        reopened.initialize()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Password)), reopened.state.value)
    }

    @Test
    fun cancelledAttemptStaysBlockedAndRemovalWaitsForAttempt() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val unlock = mockk<HiddenApps> {
            coEvery { this@mockk.unlockScreen(any(), any(), any(), any()) } coAnswers {
                entered.complete(Unit); finish.await()
                Result.Success(Unit)
            }
        }
        val store = credentials(unlock, screen = mockk { coEvery { this@mockk.unlocked() } answers { Result.Success(false) } })
        val unlocker = unlocker(store, unlock = unlock)
        store.save(CredentialKind.Pin, "528194").assertSuccess()
        val attempt = launch { unlocker.requireUnlocked("test").assertSuccess() }
        entered.await()
        val removal = async { store.remove().assertSuccess() }
        assertFalse(removal.isCompleted)
        attempt.cancelAndJoin()
        removal.await()
        assertEquals(Readiness.NotSetUp, store.state.value)
        assertFalse(file.exists())
        store.save(CredentialKind.Pin, "528194").assertSuccess()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)), store.state.value)
    }

    @Test
    fun cancelledSubmissionRemainsReservedUntilExplicitReplacement() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        var attempts = 0
        val unlock = mockk<HiddenApps> {
            coEvery { this@mockk.unlockScreen(any(), any(), any(), any()) } coAnswers {
                attempts++
                entered.complete(Unit)
                CompletableDeferred<Unit>().await()
                Result.Success(Unit)
            }
        }
        val store = credentials(unlock, screen = mockk { coEvery { this@mockk.unlocked() } answers { Result.Success(false) } })
        val unlocker = unlocker(store, unlock = unlock)
        store.save(CredentialKind.Pin, "528194").assertSuccess()
        val attempt = launch { unlocker.requireUnlocked("test").assertSuccess() }
        entered.await()
        attempt.cancelAndJoin()
        assertTrue(store.state.value is Readiness.Partial)
        val reopenedUnlock = mockk<HiddenApps> {
            coEvery { this@mockk.unlockScreen(any(), any(), any(), any()) } coAnswers {
                attempts++
                Result.Success(Unit)
            }
        }
        val reopened = credentials(reopenedUnlock, screen = mockk { coEvery { this@mockk.unlocked() } answers { Result.Success(false) } })
        val reopenedUnlocker = unlocker(reopened, unlock = reopenedUnlock)
        assertFailure { reopenedUnlocker.requireUnlocked("test") }
        assertEquals(1, attempts)
        reopened.save(CredentialKind.Pin, "528194").assertSuccess()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)), reopened.state.value)
    }

    @Test
    fun tamperedRecordAndMissingKeyFailClosed() = runBlocking {
        val store = credentials()
        store.save(CredentialKind.Pin, "528194").assertSuccess()
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        file.writeBytes(bytes)
        val tampered = credentials()
        tampered.initialize()
        assertTrue(tampered.state.value is Readiness.Partial)
        store.save(CredentialKind.Pin, "528194").assertSuccess()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("${context.packageName}.screen-credential") }
        val missingKey = credentials()
        missingKey.initialize()
        assertTrue(missingKey.state.value is Readiness.Partial)
    }

    @Test
    fun rejectedReplacementsClearTheirDraftsAndPreserveTheSavedCredential() = runBlocking {
        val store = credentials()
        store.save(CredentialKind.None, "").assertSuccess()
        val original = file.readBytes()
        val unmappable = "pass\uD83D\uDE00"
        assertNull(KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(unmappable.toCharArray()))
        for ((kind, value, error) in listOf(
            Triple(CredentialKind.Pin, "123", "Enter 4 to 64 characters."),
            Triple(CredentialKind.Password, "p".repeat(65), "Enter 4 to 64 characters."),
            Triple(CredentialKind.Pin, "12a4", "A PIN contains only digits."),
            Triple(CredentialKind.Password, "abc\n", "The screen password contains unsupported characters."),
            Triple(CredentialKind.Password, unmappable, "The screen password contains unsupported characters."),
        )) {
            assertEquals(error, store.save(kind, value).assertFailure())
            assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), store.state.value)
            assertArrayEquals(original, file.readBytes())
        }
        val reopenedStore = backing()
        val reserved = reopenedStore.reserve().assertSuccess()
        assertEquals(CredentialKind.None, reserved.kind)
        assertTrue(reserved.secret.isEmpty())
        reopenedStore.confirm(reserved).assertSuccess()
    }

    @Test
    fun authenticatedMalformedRecordsRequireReplacementWithoutExposingASecret() = runBlocking {
        val store = credentials()
        store.save(CredentialKind.None, "").assertSuccess()
        val alias = "${context.packageName}.screen-credential"
        val key = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(alias, null)
        fun writeRecord(version: Int, kind: Int, attempt: Int, size: Int, characters: Int) {
            val plain = ByteBuffer.allocate(16 + characters * 2).apply {
                putInt(version); putInt(kind); putInt(attempt); putInt(size)
                repeat(characters) { putChar('a') }
            }.array()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(alias.toByteArray())
            val encrypted = cipher.iv + cipher.doFinal(plain)
            plain.fill(0)
            assertTrue(encrypted.size in 44..1024)
            file.writeBytes(encrypted)
        }
        writeRecord(1, CredentialKind.None.ordinal, ScreenCredentialAttempt.Armed.ordinal, 0, 0)
        val validStore = backing()
        val valid = credentials(store = validStore)
        valid.initialize()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), valid.state.value)
        val reserved = validStore.reserve().assertSuccess()
        assertEquals(CredentialKind.None, reserved.kind)
        assertTrue(reserved.secret.isEmpty())
        validStore.confirm(reserved).assertSuccess()
        for ((version, kind, attempt, size) in listOf(
            listOf(0, CredentialKind.None.ordinal, 0, 0),
            listOf(1, -1, 0, 0),
            listOf(1, CredentialKind.entries.size, 0, 0),
            listOf(1, CredentialKind.None.ordinal, -1, 0),
            listOf(1, CredentialKind.None.ordinal, ScreenCredentialAttempt.entries.size, 0),
            listOf(1, CredentialKind.None.ordinal, 0, -1),
            listOf(1, CredentialKind.None.ordinal, 0, 1),
            listOf(1, CredentialKind.Pin.ordinal, 0, 3),
            listOf(1, CredentialKind.Pin.ordinal, 0, 65),
            listOf(1, CredentialKind.Password.ordinal, 0, 4),
        )) {
            writeRecord(version, kind, attempt, size, 3)
            val reopened = credentials()
            reopened.initialize()
            assertEquals(Readiness.Partial(CredentialAttention()), reopened.state.value)
            val error = reopened.requireUnlocked("test").assertFailure()
            assertEquals("screen_unlock_required", error.code)
        }
    }

    @Test
    fun truncatedAndOversizedCiphertextsRequireCredentialReplacement() = runBlocking {
        for (size in listOf(43, 1025)) {
            file.writeBytes(ByteArray(size))
            val reopened = credentials()
            reopened.initialize()
            assertEquals(Readiness.Partial(CredentialAttention()), reopened.state.value)
            assertEquals("screen_unlock_required", reopened.requireUnlocked("test").assertFailure().code)
        }
    }

    private suspend fun assertFailure(action: suspend () -> Result<Unit, DeviceError>) {
        assertTrue(action().assertFailure().code.startsWith("screen_unlock_"))
    }
}
