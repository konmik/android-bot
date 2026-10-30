package com.zoffl.mybot.settings

import kotlinx.coroutines.Dispatchers

import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.device.DeviceError
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import java.io.File
import java.security.KeyStore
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

class ScreenCredentialsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "screen-credential-test-${UUID.randomUUID()}"
    private val file get() = File(context.noBackupFilesDir, name)

    @After
    fun clean() {
        AtomicFile(file).delete()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("${context.packageName}.$name") }
    }

    @Test
    fun noCredentialReplacesTheSecretSurvivesReopeningAndCanBeRemoved() = runBlocking {
        val store = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        store.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        val reopened = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        reopened.initialize()
        assertEquals(CredentialStatus.Stored(CredentialKind.None), reopened.status.value)
        reopened.useCredential { attempt ->
            assertEquals(CredentialKind.None, attempt.kind)
            assertTrue(attempt.secret.isEmpty())
            Result.Success(Unit)
        }.assertSuccess()
        reopened.save(ScreenCredentialDraft(CredentialKind.Password, "Private % 42".toCharArray())).assertSuccess()
        assertEquals(CredentialStatus.Stored(CredentialKind.Password), reopened.status.value)
        reopened.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        reopened.remove().assertSuccess()
        val removed = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        removed.initialize()
        assertEquals(CredentialStatus.Missing, removed.status.value)
        assertFalse(file.exists())
    }

    @Test
    fun noCredentialRejectsSecretsAndPinAndPasswordStillRequireThem() = runBlocking {
        val store = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        store.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        for ((kind, secret) in listOf(CredentialKind.None to "1234", CredentialKind.Pin to "", CredentialKind.Password to "")) {
            store.save(ScreenCredentialDraft(kind, secret.toCharArray())).assertFailure()
            assertEquals(CredentialStatus.Stored(CredentialKind.None), store.status.value)
        }
        val reopened = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        reopened.initialize()
        assertEquals(CredentialStatus.Stored(CredentialKind.None), reopened.status.value)
    }

    @Test
    fun noCredentialUnlockWakesWithoutSecretAndConfirmedUseCanRepeat() = runBlocking {
        val store = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        store.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        var awake = false
        var attempts = 0
        val unlocker = ScreenUnlockService(store, { awake }) { _, kind, secret ->
            assertEquals(CredentialKind.None, kind)
            assertTrue(secret.isEmpty())
            attempts++
            awake = true
            Result.Success(Unit)
        }
        repeat(2) { awake = false; unlocker.requireUnlocked("test").assertSuccess() }
        unlocker.requireUnlocked("test").assertSuccess()
        assertEquals(2, attempts)
        val reopened = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        reopened.initialize()
        assertEquals(CredentialStatus.Stored(CredentialKind.None), reopened.status.value)
    }

    @Test
    fun noCredentialCannotBypassAnUnconfirmedUnlock() = runBlocking {
        val store = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        store.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        var attempts = 0
        val unlocker = ScreenUnlockService(store, { false }) { _, _, _ -> attempts++
            Result.Success(Unit)
        }
        repeat(2) { assertFailure { unlocker.requireUnlocked("test") } }
        assertEquals(1, attempts)
        val reopened = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        reopened.initialize()
        assertEquals(CredentialStatus.NeedsAttention(CredentialKind.None), reopened.status.value)
    }

    @Test
    fun encryptedReplacementRoundTripAndRemoval() = runBlocking {
        val store = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        assertEquals(CredentialStatus.Loading, store.status.value)
        store.initialize()
        assertEquals(CredentialStatus.Missing, store.status.value)
        val value = "Private % 42"
        store.save(ScreenCredentialDraft(CredentialKind.Password, value.toCharArray())).assertSuccess()
        val first = file.readBytes()
        assertFalse(first.toString(Charsets.UTF_8).contains(value))
        assertFalse(first.toString(Charsets.UTF_16BE).contains(value))
        val key = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey("${context.packageName}.$name", null)
        assertNull(key.encoded)
        val reopened = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        reopened.initialize()
        assertEquals(CredentialStatus.Stored(CredentialKind.Password), reopened.status.value)
        store.save(ScreenCredentialDraft(CredentialKind.Password, value.toCharArray())).assertSuccess()
        assertFalse(first.contentEquals(file.readBytes()))
        store.remove().assertSuccess()
        assertEquals(CredentialStatus.Missing, store.status.value)
        assertFalse(file.exists())
    }

    @Test
    fun uncertainAttemptIsReservedBeforeSubmissionAndCannotRetryAfterRestart() = runBlocking {
        var attempts = 0
        val store = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        val unlocker = ScreenUnlockService(store, { false }) { _, _, _ ->
            attempts++
            val reopened = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
            reopened.initialize()
            assertTrue(reopened.status.value is CredentialStatus.NeedsAttention)
            Result.Failure(DeviceError("transport_lost", "transport lost"))
        }
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        repeat(2) { assertFailure { unlocker.requireUnlocked("test") } }
        val reopened = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        val reopenedUnlocker = ScreenUnlockService(reopened, { false }) { _, _, _ -> attempts++
            Result.Success(Unit)
        }
        assertFailure { reopenedUnlocker.requireUnlocked("test") }
        assertEquals(1, attempts)
        assertTrue(reopened.status.value is CredentialStatus.NeedsAttention)
    }

    @Test
    fun confirmedUnlockRearmsAndReplacementIsExplicitRecovery() = runBlocking {
        var awake = false
        var attempts = 0
        val store = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        val unlocker = ScreenUnlockService(store, { awake }) { _, kind, secret ->
            assertEquals(CredentialKind.Password, kind)
            assertEquals("Private % 42", secret.concatToString())
            attempts++
            awake = true
            Result.Success(Unit)
        }
        store.save(ScreenCredentialDraft(CredentialKind.Password, "Private % 42".toCharArray())).assertSuccess()
        repeat(2) { awake = false; unlocker.requireUnlocked("test").assertSuccess() }
        assertEquals(2, attempts)
        unlocker.requireUnlocked("test").assertSuccess()
        assertEquals(2, attempts)
        assertEquals(CredentialStatus.Stored(CredentialKind.Password), store.status.value)
        val reopened = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        reopened.initialize()
        assertEquals(CredentialStatus.Stored(CredentialKind.Password), reopened.status.value)
    }

    @Test
    fun cancelledAttemptStaysBlockedAndRemovalWaitsForAttempt() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val store = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        val unlocker = ScreenUnlockService(store, { false }) { _, _, _ -> entered.complete(Unit); finish.await()
            Result.Success(Unit)
        }
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        val attempt = launch { unlocker.requireUnlocked("test").assertSuccess() }
        entered.await()
        val removal = async { store.remove().assertSuccess() }
        assertFalse(removal.isCompleted)
        attempt.cancelAndJoin()
        removal.await()
        assertEquals(CredentialStatus.Missing, store.status.value)
        assertFalse(file.exists())
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        assertEquals(CredentialStatus.Stored(CredentialKind.Pin), store.status.value)
    }

    @Test
    fun cancelledSubmissionRemainsReservedUntilExplicitReplacement() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        var attempts = 0
        val store = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        val unlocker = ScreenUnlockService(store, { false }) { _, _, _ ->
            attempts++
            entered.complete(Unit)
            CompletableDeferred<Unit>().await()
            Result.Success(Unit)
        }
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        val attempt = launch { unlocker.requireUnlocked("test").assertSuccess() }
        entered.await()
        attempt.cancelAndJoin()
        assertTrue(store.status.value is CredentialStatus.NeedsAttention)
        val reopened = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        val reopenedUnlocker = ScreenUnlockService(reopened, { false }) { _, _, _ -> attempts++
            Result.Success(Unit)
        }
        assertFailure { reopenedUnlocker.requireUnlocked("test") }
        assertEquals(1, attempts)
        reopened.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        assertEquals(CredentialStatus.Stored(CredentialKind.Pin), reopened.status.value)
    }

    @Test
    fun tamperedRecordAndMissingKeyFailClosed() = runBlocking {
        val store = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        file.writeBytes(bytes)
        val tampered = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        tampered.initialize()
        assertTrue(tampered.status.value is CredentialStatus.NeedsAttention)
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("${context.packageName}.$name") }
        val missingKey = ScreenCredentials(context, name, ioDispatcher = Dispatchers.IO)
        missingKey.initialize()
        assertTrue(missingKey.status.value is CredentialStatus.NeedsAttention)
    }

    private suspend fun assertFailure(action: suspend () -> Result<Unit, DeviceError>) {
        assertTrue(action().assertFailure().code.startsWith("screen_unlock_"))
    }
}
