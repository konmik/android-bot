package com.zoffl.android.bot.settings

import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import java.io.File
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.gateway.settings.ScreenCredentialStore
import com.zoffl.android.bot.gateway.settings.ScreenStatus
import io.mockk.coEvery
import com.zoffl.android.bot.stateful.settings.CredentialAttention
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import com.zoffl.android.bot.stateful.settings.ScreenCredentials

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

    private fun backing() = ScreenCredentialStore(context, mockDispatchers(Dispatchers.IO))
    private fun credentials(store: ScreenCredentialStore = backing()) =
        ScreenCredentials(store, mockk(), mockk<ScreenStatus> { coEvery { unlocked() } returns Result.Success(false) }, mockDispatchers())

    @After
    fun clean() {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("${app.packageName}.$name.screen-credential") }
        check(root.deleteRecursively())
    }

    @Test
    fun aBlockedCredentialDirectoryFailsClosedAndExplicitSavingCanRecover() = runBlocking {
        directory.writeText("occupied")
        val backing = backing()
        val store = credentials(backing)
        store.save(CredentialKind.Pin, "528194").assertFailure()
        assertEquals(Readiness.NotSetUp, store.state.value)
        store.requireUnlocked("test").assertFailure()
        assertEquals("occupied", directory.readText())
        assertTrue(directory.delete())
        assertTrue(directory.mkdirs())
        store.save(CredentialKind.Pin, "528194").assertSuccess()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)), store.state.value)
        val reserved = backing.reserve().assertSuccess()
        assertEquals("528194", reserved.secret)
        backing.confirm(reserved).assertSuccess()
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
        store.save(CredentialKind.None, "").assertSuccess()
        assertTrue(file.delete())
        val error = store.requireUnlocked("test").assertFailure()
        assertEquals("screen_unlock_required", error.code)
        assertEquals(Readiness.NotSetUp, store.state.value)
    }

    @Test
    fun aReservedRecordCannotBeRetriedThroughAnAlreadyLoadedStore() = runBlocking {
        val backing = backing()
        val writer = credentials(backing)
        writer.save(CredentialKind.None, "").assertSuccess()
        val reader = credentials()
        reader.initialize()
        backing.reserve().assertSuccess()
        assertEquals(Readiness.Ready(ScreenCredentialState(CredentialKind.None)), reader.state.value)
        val error = reader.requireUnlocked("test").assertFailure()
        assertEquals("screen_unlock_required", error.code)
        assertEquals(Readiness.Partial(CredentialAttention(CredentialKind.None)), reader.state.value)
    }
}
