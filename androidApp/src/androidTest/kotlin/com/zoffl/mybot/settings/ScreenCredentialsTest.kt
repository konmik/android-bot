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
import com.zoffl.mybot.gateway.settings.ScreenUnlockService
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

    @After
    fun clean() {
        AtomicFile(file).delete()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("${context.packageName}.screen-credential") }
    }

    @Test
    fun noCredentialReplacesTheSecretSurvivesReopeningAndCanBeRemoved() = runBlocking {
        val store = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        store.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        val reopened = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        reopened.initialize()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), reopened.state.value)
        reopened.useCredential { attempt ->
            assertEquals(CredentialKind.None, attempt.kind)
            assertTrue(attempt.secret.isEmpty())
            Result.Success(Unit)
        }.assertSuccess()
        reopened.save(ScreenCredentialDraft(CredentialKind.Password, "Private % 42".toCharArray())).assertSuccess()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Password)), reopened.state.value)
        reopened.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        reopened.remove().assertSuccess()
        val removed = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        removed.initialize()
        assertEquals(Readiness.NotSetUp, removed.state.value)
        assertFalse(file.exists())
    }

    @Test
    fun noCredentialRejectsSecretsAndPinAndPasswordStillRequireThem() = runBlocking {
        val store = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        store.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        for ((kind, secret) in listOf(CredentialKind.None to "1234", CredentialKind.Pin to "", CredentialKind.Password to "")) {
            store.save(ScreenCredentialDraft(kind, secret.toCharArray())).assertFailure()
            assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), store.state.value)
        }
        val reopened = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        reopened.initialize()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), reopened.state.value)
    }

    @Test
    fun confirmingRequiresASuccessfulReservation() = runBlocking {
        val store = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        store.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        store.useCredential { attempt ->
            attempt.confirm().assertFailure()
            attempt.reserve().assertSuccess()
            attempt.confirm().assertSuccess()
            Result.Success(Unit)
        }.assertSuccess()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), store.state.value)
    }

    @Test
    fun noCredentialUnlockWakesWithoutSecretAndConfirmedUseCanRepeat() = runBlocking {
        val store = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        store.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        var awake = false
        var attempts = 0
        val unlocker = ScreenUnlockService(store, mockk<ScreenStatus> { every { this@mockk.unlocked() } answers { awake } }, unlock = mockk<HiddenApps> {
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
        val reopened = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        reopened.initialize()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), reopened.state.value)
    }

    @Test
    fun noCredentialCannotBypassAnUnconfirmedUnlock() = runBlocking {
        val store = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        store.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        var attempts = 0
        val unlocker = ScreenUnlockService(store, mockk<ScreenStatus> { every { this@mockk.unlocked() } answers { false } }, unlock = mockk<HiddenApps> {
                coEvery { this@mockk.unlockScreen(any(), any(), any(), any()) } coAnswers {
 attempts++
            Result.Success(Unit)

                }
            })
        repeat(2) { assertFailure { unlocker.requireUnlocked("test") } }
        assertEquals(1, attempts)
        val reopened = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        reopened.initialize()
        assertEquals(Readiness.Partial(CredentialAttention(CredentialKind.None)), reopened.state.value)
    }

    @Test
    fun encryptedReplacementRoundTripAndRemoval() = runBlocking {
        val store = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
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
        val reopened = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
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
        val store = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        val unlocker = ScreenUnlockService(store, mockk<ScreenStatus> { every { this@mockk.unlocked() } answers { false } }, unlock = mockk<HiddenApps> {
                coEvery { this@mockk.unlockScreen(any(), any(), any(), any()) } coAnswers {

            attempts++
            val reopened = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
            reopened.initialize()
            assertTrue(reopened.state.value is Readiness.Partial)
            Result.Failure(DeviceError("transport_lost", "transport lost"))

                }
            })
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        repeat(2) { assertFailure { unlocker.requireUnlocked("test") } }
        val reopened = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        val reopenedUnlocker = ScreenUnlockService(reopened, mockk<ScreenStatus> { every { this@mockk.unlocked() } answers { false } }, unlock = mockk<HiddenApps> {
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
        val store = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        val unlocker = ScreenUnlockService(store, mockk<ScreenStatus> { every { this@mockk.unlocked() } answers { awake } }, unlock = mockk<HiddenApps> {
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
        val reopened = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        reopened.initialize()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Password)), reopened.state.value)
    }

    @Test
    fun cancelledAttemptStaysBlockedAndRemovalWaitsForAttempt() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val store = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        val unlocker = ScreenUnlockService(store, mockk<ScreenStatus> { every { this@mockk.unlocked() } answers { false } }, unlock = mockk<HiddenApps> {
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
        val store = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        val unlocker = ScreenUnlockService(store, mockk<ScreenStatus> { every { this@mockk.unlocked() } answers { false } }, unlock = mockk<HiddenApps> {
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
        val reopened = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        val reopenedUnlocker = ScreenUnlockService(reopened, mockk<ScreenStatus> { every { this@mockk.unlocked() } answers { false } }, unlock = mockk<HiddenApps> {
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
        val store = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        file.writeBytes(bytes)
        val tampered = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        tampered.initialize()
        assertTrue(tampered.state.value is Readiness.Partial)
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("${context.packageName}.screen-credential") }
        val missingKey = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        missingKey.initialize()
        assertTrue(missingKey.state.value is Readiness.Partial)
    }

    @Test
    fun rejectedReplacementsClearTheirDraftsAndPreserveTheSavedCredential() = runBlocking {
        val store = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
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
        val reopened = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        reopened.useCredential {
            assertEquals(CredentialKind.None, it.kind)
            assertTrue(it.secret.isEmpty())
            Result.Success(Unit)
        }.assertSuccess()
    }

    @Test
    fun authenticatedMalformedRecordsRequireReplacementWithoutExposingASecret() = runBlocking {
        val store = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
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
        writeRecord(1, CredentialKind.None.ordinal, ScreenCredentials.Attempt.Armed.ordinal, 0, 0)
        val valid = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
        valid.initialize()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), valid.state.value)
        var accepted = 0
        valid.useCredential {
            accepted++
            assertEquals(CredentialKind.None, it.kind)
            assertTrue(it.secret.isEmpty())
            Result.Success(Unit)
        }.assertSuccess()
        assertEquals(1, accepted)
        for ((version, kind, attempt, size) in listOf(
            listOf(0, CredentialKind.None.ordinal, 0, 0),
            listOf(1, -1, 0, 0),
            listOf(1, CredentialKind.entries.size, 0, 0),
            listOf(1, CredentialKind.None.ordinal, -1, 0),
            listOf(1, CredentialKind.None.ordinal, ScreenCredentials.Attempt.entries.size, 0),
            listOf(1, CredentialKind.None.ordinal, 0, -1),
            listOf(1, CredentialKind.None.ordinal, 0, 1),
            listOf(1, CredentialKind.Pin.ordinal, 0, 3),
            listOf(1, CredentialKind.Pin.ordinal, 0, 65),
            listOf(1, CredentialKind.Password.ordinal, 0, 4),
        )) {
            writeRecord(version, kind, attempt, size, 3)
            val reopened = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
            reopened.initialize()
            assertEquals(Readiness.Partial(CredentialAttention()), reopened.state.value)
            var calls = 0
            val error = reopened.useCredential { calls++; Result.Success(Unit) }.assertFailure()
            assertEquals("screen_unlock_required", error.code)
            assertEquals(0, calls)
        }
    }

    @Test
    fun truncatedAndOversizedCiphertextsRequireCredentialReplacement() = runBlocking {
        for (size in listOf(43, 1025)) {
            file.writeBytes(ByteArray(size))
            val reopened = ScreenCredentials(context, ioDispatcher = Dispatchers.IO)
            reopened.initialize()
            assertEquals(Readiness.Partial(CredentialAttention()), reopened.state.value)
            var calls = 0
            reopened.useCredential { calls++; Result.Success(Unit) }.assertFailure()
            assertEquals(0, calls)
        }
    }

    private suspend fun assertFailure(action: suspend () -> Result<Unit, DeviceError>) {
        assertTrue(action().assertFailure().code.startsWith("screen_unlock_"))
    }
}
