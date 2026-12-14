package com.zoffl.mybot.settings

import android.content.Context

import com.zoffl.mybot.gateway.settings.ScreenStatus

import com.zoffl.mybot.gateway.device.HiddenApps
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.stateful.settings.CredentialAttention
import kotlinx.coroutines.Dispatchers

import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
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
import com.zoffl.mybot.gateway.settings.ScreenCredentialAttempt
import com.zoffl.mybot.gateway.settings.ScreenCredentialStore
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbConnectionState
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.settings.ScreenCredentialDraft
import com.zoffl.mybot.stateful.settings.ScreenCredentials

class ScreenCredentialsTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "screen-credential-test-${UUID.randomUUID()}"
    private val context = mockk<Context> {
        every { noBackupFilesDir } returns File(app.noBackupFilesDir, name).apply { mkdirs() }
        every { packageName } returns "${app.packageName}.$name"
    }
    private val file get() = File(context.noBackupFilesDir, "screen-credential")

    private fun credentials() = ScreenCredentials(ScreenCredentialStore(context, Dispatchers.IO))

    private fun unlocker(credentials: ScreenCredentials, screen: ScreenStatus, unlock: HiddenApps): AndroidDeviceControl {
        val connection = mockk<AdbConnection> { every { state } returns MutableStateFlow(AdbConnectionState(connected = true)).asStateFlow() }
        val setup = mockk<AndroidAdbSetup> { every { state } returns MutableStateFlow(AdbSetupState()).asStateFlow() }
        return AndroidDeviceControl(connection, setup, unlock, mockk(), credentials, screen, Dispatchers.IO)
    }

    @After
    fun clean() {
        AtomicFile(file).delete()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("${context.packageName}.screen-credential") }
    }

    @Test
    fun noCredentialReplacesTheSecretSurvivesReopeningAndCanBeRemoved() = runBlocking {
        val store = credentials()
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        store.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        val reopened = credentials()
        reopened.initialize()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), reopened.state.value)
        val reserved = reopened.reserveUnlock().assertSuccess()
        try {
            reserved.use { attempt ->
                assertEquals(CredentialKind.None, attempt.kind)
                assertTrue(attempt.copyCharacters().isEmpty())
            }
            reopened.confirmUnlock().assertSuccess()
        } finally {
            reopened.finishUnlock()
        }
        reopened.save(ScreenCredentialDraft(CredentialKind.Password, "Private % 42".toCharArray())).assertSuccess()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Password)), reopened.state.value)
        reopened.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        reopened.remove().assertSuccess()
        val removed = credentials()
        removed.initialize()
        assertEquals(Readiness.NotSetUp, removed.state.value)
        assertFalse(file.exists())
    }

    @Test
    fun noCredentialRejectsSecretsAndPinAndPasswordStillRequireThem() = runBlocking {
        val store = credentials()
        store.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        for ((kind, secret) in listOf(CredentialKind.None to "1234", CredentialKind.Pin to "", CredentialKind.Password to "")) {
            store.save(ScreenCredentialDraft(kind, secret.toCharArray())).assertFailure()
            assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), store.state.value)
        }
        val reopened = credentials()
        reopened.initialize()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), reopened.state.value)
    }

    @Test
    fun confirmingRequiresASuccessfulReservation() = runBlocking {
        val store = credentials()
        store.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        store.confirmUnlock().assertFailure()
        val reserved = store.reserveUnlock().assertSuccess()
        try {
            reserved.close()
            store.confirmUnlock().assertSuccess()
        } finally {
            store.finishUnlock()
        }
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), store.state.value)
    }

    @Test
    fun noCredentialUnlockWakesWithoutSecretAndConfirmedUseCanRepeat() = runBlocking {
        val store = credentials()
        store.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        var awake = false
        var attempts = 0
        val unlocker = unlocker(store, mockk<ScreenStatus> { every { this@mockk.unlocked() } answers { awake } }, unlock = mockk<HiddenApps> {
                coEvery { this@mockk.unlockScreen(any(), any(), any(), any()) } coAnswers {
                val kind = thirdArg<CredentialKind>()
                val secret = arg<CharArray>(3)
            assertEquals(CredentialKind.None, kind)
            assertTrue(secret.isEmpty())
            attempts++
            awake = true
            Result.Success(Unit)

                }
            })
        repeat(2) { awake = false; unlocker.requireUnlocked("test").assertSuccess() }
        unlocker.requireUnlocked("test").assertSuccess()
        assertEquals(2, attempts)
        val reopened = credentials()
        reopened.initialize()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), reopened.state.value)
    }

    @Test
    fun noCredentialCannotBypassAnUnconfirmedUnlock() = runBlocking {
        val store = credentials()
        store.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        var attempts = 0
        val unlocker = unlocker(store, mockk<ScreenStatus> { every { this@mockk.unlocked() } answers { false } }, unlock = mockk<HiddenApps> {
                coEvery { this@mockk.unlockScreen(any(), any(), any(), any()) } coAnswers {
 attempts++
            Result.Success(Unit)

                }
            })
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
        store.save(ScreenCredentialDraft(CredentialKind.Password, value.toCharArray())).assertSuccess()
        val first = file.readBytes()
        assertFalse(first.toString(Charsets.UTF_8).contains(value))
        assertFalse(first.toString(Charsets.UTF_16BE).contains(value))
        val key = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey("${context.packageName}.screen-credential", null)
        assertNull(key.encoded)
        val reopened = credentials()
        reopened.initialize()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Password)), reopened.state.value)
        store.save(ScreenCredentialDraft(CredentialKind.Password, value.toCharArray())).assertSuccess()
        assertFalse(first.contentEquals(file.readBytes()))
        store.remove().assertSuccess()
        assertEquals(Readiness.NotSetUp, store.state.value)
        assertFalse(file.exists())
    }

    @Test
    fun uncertainAttemptIsReservedBeforeSubmissionAndCannotRetryAfterRestart() = runBlocking {
        var attempts = 0
        val store = credentials()
        val unlocker = unlocker(store, mockk<ScreenStatus> { every { this@mockk.unlocked() } answers { false } }, unlock = mockk<HiddenApps> {
                coEvery { this@mockk.unlockScreen(any(), any(), any(), any()) } coAnswers {

            attempts++
            val reopened = credentials()
            reopened.initialize()
            assertTrue(reopened.state.value is Readiness.Partial)
            Result.Failure(DeviceError("transport_lost", "transport lost"))

                }
            })
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        repeat(2) { assertFailure { unlocker.requireUnlocked("test") } }
        val reopened = credentials()
        val reopenedUnlocker = unlocker(reopened, mockk<ScreenStatus> { every { this@mockk.unlocked() } answers { false } }, unlock = mockk<HiddenApps> {
                coEvery { this@mockk.unlockScreen(any(), any(), any(), any()) } coAnswers {
 attempts++
            Result.Success(Unit)

                }
            })
        assertFailure { reopenedUnlocker.requireUnlocked("test") }
        assertEquals(1, attempts)
        assertTrue(reopened.state.value is Readiness.Partial)
    }

    @Test
    fun confirmedUnlockRearmsAndReplacementIsExplicitRecovery() = runBlocking {
        var awake = false
        var attempts = 0
        val store = credentials()
        val unlocker = unlocker(store, mockk<ScreenStatus> { every { this@mockk.unlocked() } answers { awake } }, unlock = mockk<HiddenApps> {
                coEvery { this@mockk.unlockScreen(any(), any(), any(), any()) } coAnswers {
                val kind = thirdArg<CredentialKind>()
                val secret = arg<CharArray>(3)
            assertEquals(CredentialKind.Password, kind)
            assertEquals("Private % 42", secret.concatToString())
            attempts++
            awake = true
            Result.Success(Unit)

                }
            })
        store.save(ScreenCredentialDraft(CredentialKind.Password, "Private % 42".toCharArray())).assertSuccess()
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
        val store = credentials()
        val unlocker = unlocker(store, mockk<ScreenStatus> { every { this@mockk.unlocked() } answers { false } }, unlock = mockk<HiddenApps> {
                coEvery { this@mockk.unlockScreen(any(), any(), any(), any()) } coAnswers {
 entered.complete(Unit); finish.await()
            Result.Success(Unit)

                }
            })
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        val attempt = launch { unlocker.requireUnlocked("test").assertSuccess() }
        entered.await()
        val removal = async { store.remove().assertSuccess() }
        assertFalse(removal.isCompleted)
        attempt.cancelAndJoin()
        removal.await()
        assertEquals(Readiness.NotSetUp, store.state.value)
        assertFalse(file.exists())
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)), store.state.value)
    }

    @Test
    fun cancelledSubmissionRemainsReservedUntilExplicitReplacement() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        var attempts = 0
        val store = credentials()
        val unlocker = unlocker(store, mockk<ScreenStatus> { every { this@mockk.unlocked() } answers { false } }, unlock = mockk<HiddenApps> {
                coEvery { this@mockk.unlockScreen(any(), any(), any(), any()) } coAnswers {

            attempts++
            entered.complete(Unit)
            CompletableDeferred<Unit>().await()
            Result.Success(Unit)

                }
            })
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        val attempt = launch { unlocker.requireUnlocked("test").assertSuccess() }
        entered.await()
        attempt.cancelAndJoin()
        assertTrue(store.state.value is Readiness.Partial)
        val reopened = credentials()
        val reopenedUnlocker = unlocker(reopened, mockk<ScreenStatus> { every { this@mockk.unlocked() } answers { false } }, unlock = mockk<HiddenApps> {
                coEvery { this@mockk.unlockScreen(any(), any(), any(), any()) } coAnswers {
 attempts++
            Result.Success(Unit)

                }
            })
        assertFailure { reopenedUnlocker.requireUnlocked("test") }
        assertEquals(1, attempts)
        reopened.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)), reopened.state.value)
    }

    @Test
    fun tamperedRecordAndMissingKeyFailClosed() = runBlocking {
        val store = credentials()
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        file.writeBytes(bytes)
        val tampered = credentials()
        tampered.initialize()
        assertTrue(tampered.state.value is Readiness.Partial)
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("${context.packageName}.screen-credential") }
        val missingKey = credentials()
        missingKey.initialize()
        assertTrue(missingKey.state.value is Readiness.Partial)
    }

    @Test
    fun rejectedReplacementsClearTheirDraftsAndPreserveTheSavedCredential() = runBlocking {
        val store = credentials()
        store.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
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
            val draft = ScreenCredentialDraft(kind, value.toCharArray())
            assertEquals(error, store.save(draft).assertFailure())
            assertTrue(draft.copyCharacters().all { it == '\u0000' })
            assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), store.state.value)
            assertArrayEquals(original, file.readBytes())
        }
        val reopened = credentials()
        val reserved = reopened.reserveUnlock().assertSuccess()
        try {
            reserved.use {
                assertEquals(CredentialKind.None, it.kind)
                assertTrue(it.copyCharacters().isEmpty())
            }
            reopened.confirmUnlock().assertSuccess()
        } finally {
            reopened.finishUnlock()
        }
    }

    @Test
    fun authenticatedMalformedRecordsRequireReplacementWithoutExposingASecret() = runBlocking {
        val store = credentials()
        store.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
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
        val valid = credentials()
        valid.initialize()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), valid.state.value)
        val reserved = valid.reserveUnlock().assertSuccess()
        try {
            reserved.use {
                assertEquals(CredentialKind.None, it.kind)
                assertTrue(it.copyCharacters().isEmpty())
            }
            valid.confirmUnlock().assertSuccess()
        } finally {
            valid.finishUnlock()
        }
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
            val error = reopened.reserveUnlock().assertFailure()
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
            assertEquals("screen_unlock_required", reopened.reserveUnlock().assertFailure().code)
        }
    }

    private suspend fun assertFailure(action: suspend () -> Result<Unit, DeviceError>) {
        assertTrue(action().assertFailure().code.startsWith("screen_unlock_"))
    }
}
