package com.zoffl.mybot.settings

import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import java.io.File
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.settings.ScreenCredentialStore
import com.zoffl.mybot.stateful.settings.CredentialAttention
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.settings.ScreenCredentialDraft
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.stateful.settings.ScreenCredentials

class ScreenCredentialIoTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "credential-io-${UUID.randomUUID()}"
    private val root = File(app.cacheDir, name).apply { check(mkdirs()) }
    private val directory = File(root, "credentials")
    private val file get() = File(directory, "screen-credential")
    private val context = spyk(ContextWrapper(app)).apply {
            every { noBackupFilesDir } answers { directory }
            every { packageName } returns "${app.packageName}.$name"
        }

    private fun credentials() = ScreenCredentials(ScreenCredentialStore(context, Dispatchers.IO))

    @After
    fun clean() {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("${app.packageName}.$name.screen-credential") }
        check(root.deleteRecursively())
    }

    @Test
    fun aBlockedCredentialDirectoryFailsClosedAndExplicitSavingCanRecover() = runBlocking {
        directory.writeText("occupied")
        val store = credentials()
        val draft = ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())
        store.save(draft).assertFailure()
        assertEquals(Readiness.Partial(CredentialAttention()), store.state.value)
        assertTrue(draft.copyCharacters().all { it == '\u0000' })
        store.reserveUnlock().assertFailure()
        assertEquals("occupied", directory.readText())
        assertTrue(directory.delete())
        assertTrue(directory.mkdirs())
        store.save(ScreenCredentialDraft(CredentialKind.Pin, "528194".toCharArray())).assertSuccess()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)), store.state.value)
        val reserved = store.reserveUnlock().assertSuccess()
        try {
            reserved.use { assertEquals("528194", it.copyCharacters().concatToString()) }
            store.confirmUnlock().assertSuccess()
        } finally {
            store.finishUnlock()
        }
    }

    @Test
    fun aFailedRemovalDoesNotReportThatTheCredentialWasRemoved() = runBlocking {
        assertTrue(file.mkdirs())
        val obstruction = File(file, "occupied").apply { writeText("keep") }
        val store = credentials()
        store.remove().assertFailure()
        assertEquals(Readiness.Partial(CredentialAttention()), store.state.value)
        assertEquals("keep", obstruction.readText())
        assertTrue(obstruction.delete())
        store.remove().assertSuccess()
        assertEquals(Readiness.NotSetUp, store.state.value)
    }

    @Test
    fun aRemovedRecordCannotBeUsedThroughCachedReadyState() = runBlocking {
        val store = credentials()
        store.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        assertTrue(file.delete())
        val error = store.reserveUnlock().assertFailure()
        assertEquals("screen_unlock_required", error.code)
        assertEquals(Readiness.Partial(CredentialAttention()), store.state.value)
    }

    @Test
    fun aReservedRecordCannotBeRetriedThroughAnAlreadyLoadedStore() = runBlocking {
        val writer = credentials()
        writer.save(ScreenCredentialDraft(CredentialKind.None, charArrayOf())).assertSuccess()
        val reader = credentials()
        reader.initialize()
        val reserved = writer.reserveUnlock().assertSuccess()
        try {
            reserved.close()
        } finally {
            writer.finishUnlock()
        }
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), reader.state.value)
        val error = reader.reserveUnlock().assertFailure()
        assertEquals("screen_unlock_required", error.code)
        assertEquals(Readiness.Partial(CredentialAttention(CredentialKind.None)), reader.state.value)
    }
}
