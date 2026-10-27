package com.zoffl.mybot.settings

import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.device.DeviceFailure
import java.io.File
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class ScreenCredentialsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "screen-credential-test-${UUID.randomUUID()}"
    private val file get() = File(context.noBackupFilesDir, name)

    @After
    fun clean() {
        android.util.AtomicFile(file).delete()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("${context.packageName}.$name") }
    }

    @Test
    fun encryptedReplacementRoundTripAndRemoval() = runBlocking {
        val store = ScreenCredentials(context, name, unlock = { _, _, _ -> error("Unexpected screen unlock") })
        assertEquals(CredentialStatus.Missing, withTimeout(5000) { store.status.first { it != CredentialStatus.Loading } })
        val value = "Private % 42"
        store.save(ScreenCredentialDraft(CredentialKind.Password, value.toCharArray()))
        val first = file.readBytes()
        assertFalse(first.toString(Charsets.UTF_8).contains(value))
        assertFalse(first.toString(Charsets.UTF_16BE).contains(value))
        val key = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey("${context.packageName}.$name", null)
        assertNull(key.encoded)
        val reopened = ScreenCredentials(context, name, unlock = { _, _, _ -> error("Unexpected screen unlock") })
        assertEquals(CredentialStatus.Stored(CredentialKind.Password), withTimeout(5000) { reopened.status.first { it != CredentialStatus.Loading } })
        store.save(ScreenCredentialDraft(CredentialKind.Password, value.toCharArray()))
        assertFalse(first.contentEquals(file.readBytes()))
        store.remove()
        assertEquals(CredentialStatus.Missing, store.status.value)
        assertFalse(file.exists())
    }

    @Test
    fun uncertainAttemptIsReservedBeforeSubmissionAndCannotRetryAfterRestart() = runBlocking {
        var attempts = 0
        val store = ScreenCredentials(context, name, { false }) { _, _, _ ->
            attempts++
            val reopened = ScreenCredentials(context, name, unlock = { _, _, _ -> error("Unexpected screen unlock") })
            assertTrue(withTimeout(5000) { reopened.status.first { it != CredentialStatus.Loading } } is CredentialStatus.NeedsAttention)
            error("transport lost")
        }
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray()))
        repeat(2) { assertFailure { store.requireUnlocked("test") } }
        val reopened = ScreenCredentials(context, name, { false }) { _, _, _ -> attempts++ }
        assertFailure { reopened.requireUnlocked("test") }
        assertEquals(1, attempts)
        assertTrue(reopened.status.value is CredentialStatus.NeedsAttention)
    }

    @Test
    fun confirmedUnlockRearmsAndReplacementIsExplicitRecovery() = runBlocking {
        var awake = false
        var attempts = 0
        val store = ScreenCredentials(context, name, { awake }) { _, kind, secret ->
            assertEquals(CredentialKind.Password, kind)
            assertEquals("Private % 42", secret.concatToString())
            attempts++
            awake = true
        }
        store.save(ScreenCredentialDraft(CredentialKind.Password, "Private % 42".toCharArray()))
        repeat(2) { awake = false; store.requireUnlocked("test") }
        assertEquals(2, attempts)
        store.requireUnlocked("test")
        assertEquals(2, attempts)
        assertEquals(CredentialStatus.Stored(CredentialKind.Password), store.status.value)
        val reopened = ScreenCredentials(context, name, unlock = { _, _, _ -> error("Unexpected screen unlock") })
        assertEquals(CredentialStatus.Stored(CredentialKind.Password), withTimeout(5000) { reopened.status.first { it != CredentialStatus.Loading } })
    }

    @Test
    fun cancelledAttemptStaysBlockedAndRemovalWaitsForAttempt() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val store = ScreenCredentials(context, name, { false }) { _, _, _ -> entered.complete(Unit); finish.await() }
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray()))
        val attempt = launch { store.requireUnlocked("test") }
        entered.await()
        val removal = async { store.remove() }
        assertFalse(removal.isCompleted)
        attempt.cancelAndJoin()
        removal.await()
        assertEquals(CredentialStatus.Missing, store.status.value)
        assertFalse(file.exists())
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray()))
        assertEquals(CredentialStatus.Stored(CredentialKind.Pin), store.status.value)
    }

    @Test
    fun cancelledSubmissionRemainsReservedUntilExplicitReplacement() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        var attempts = 0
        val store = ScreenCredentials(context, name, { false }) { _, _, _ ->
            attempts++
            entered.complete(Unit)
            CompletableDeferred<Unit>().await()
        }
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray()))
        val attempt = launch { store.requireUnlocked("test") }
        entered.await()
        attempt.cancelAndJoin()
        assertTrue(store.status.value is CredentialStatus.NeedsAttention)
        val reopened = ScreenCredentials(context, name, { false }) { _, _, _ -> attempts++ }
        assertFailure { reopened.requireUnlocked("test") }
        assertEquals(1, attempts)
        reopened.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray()))
        assertEquals(CredentialStatus.Stored(CredentialKind.Pin), reopened.status.value)
    }

    @Test
    fun tamperedRecordAndMissingKeyFailClosed() = runBlocking {
        val store = ScreenCredentials(context, name, unlock = { _, _, _ -> error("Unexpected screen unlock") })
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray()))
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        file.writeBytes(bytes)
        val tampered = ScreenCredentials(context, name, unlock = { _, _, _ -> error("Unexpected screen unlock") })
        assertTrue(withTimeout(5000) { tampered.status.first { it != CredentialStatus.Loading } } is CredentialStatus.NeedsAttention)
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray()))
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("${context.packageName}.$name") }
        val missingKey = ScreenCredentials(context, name, unlock = { _, _, _ -> error("Unexpected screen unlock") })
        assertTrue(withTimeout(5000) { missingKey.status.first { it != CredentialStatus.Loading } } is CredentialStatus.NeedsAttention)
    }

    private suspend fun assertFailure(action: suspend () -> Unit) {
        try { action(); fail("Unlock should be blocked") }
        catch (error: DeviceFailure) { assertTrue(error.code.startsWith("screen_unlock_")) }
    }
}
