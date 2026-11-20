package com.zoffl.mybot.backup

import android.util.AtomicFile
import org.junit.After
import org.junit.Before
import com.jcraft.jsch.JSch
import io.mockk.unmockkConstructor
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.BackupSettings
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.backup.ProjectBackup
import com.zoffl.mybot.gateway.backup.SessionBackup
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import io.mockk.mockk

@RunWith(RobolectricTestRunner::class)
@Config(application = SessionBackupSftpTest.BackupApplication::class)
class ProjectBackupBehaviorTest {
    @Before
    fun prepareSftpMock() { mockSftpConnection(RuntimeEnvironment.getApplication() as SessionBackupSftpTest.BackupApplication) }

    @After
    fun releaseSftpMock() { unmockkConstructor(JSch::class) }

    @Test
    fun backingUpAColdWorkspaceUsesTheSavedDestinationAndItsStableChatIdentity() = runTest {
        val fixture = Fixture(testScheduler)
        fixture.settings.save(BackupConnection("backup.example.test", "2222", "backup-user", "secret", "/archives")).assertSuccess()
        val source = File(fixture.storage.workspace, "notes.txt").apply { writeText("Keep these notes") }
        val identity = fixture.identities.current().assertSuccess()
        val name = fixture.backup.run().assertSuccess()
        assertEquals(setOf(name), fixture.app.remote.files.keys)
        assertEquals(2222, fixture.app.remote.port)
        assertEquals("/archives", fixture.app.remote.folder)
        var metadata: String? = null
        var notes: String? = null
        ZipInputStream(ByteArrayInputStream(fixture.app.remote.files.getValue(name))).use { archive ->
            while (true) {
                val entry = archive.nextEntry ?: break
                when (entry.name) {
                    "projects.json" -> metadata = archive.readBytes().decodeToString()
                    "workspace/notes.txt" -> notes = archive.readBytes().decodeToString()
                }
            }
        }
        assertEquals(identity, appJson.parseToJsonElement(checkNotNull(metadata)).jsonObject.getValue("defaultSessionId").jsonPrimitive.content)
        assertEquals("Keep these notes", notes)
        assertEquals("Keep these notes", source.readText())
        assertFalse(fixture.app.cacheDir.listFiles().orEmpty().any { it.name.startsWith("backup-") })
    }

    @Test
    fun unreadableConnectionSettingsPreventUploadAndDoNotPreventALaterBackup() = runTest {
        val fixture = Fixture(testScheduler)
        File(fixture.app.noBackupFilesDir, "backup-connection.json").writeText("malformed")
        assertEquals("Could not load the backup settings.", fixture.backup.run().assertFailure())
        assertTrue(fixture.app.remote.operations.isEmpty())
        assertTrue(File(fixture.app.noBackupFilesDir, "backup-connection.json").delete())
        fixture.settings.save(BackupConnection("backup.example.test", "22", "backup-user", "secret", "/archives")).assertSuccess()
        fixture.backup.run().assertSuccess()
        assertEquals(1, fixture.app.remote.files.size)
    }

    private class Fixture(scheduler: TestCoroutineScheduler) {
        val app = RuntimeEnvironment.getApplication() as SessionBackupSftpTest.BackupApplication
        val storage = AgentStorage(app)
        private val dispatcher = StandardTestDispatcher(scheduler)
        private val store = ProjectStore(app, storage)
        val identities = ChatIdentityStore(app)
        val settings = BackupSettings(AtomicFile(File(app.noBackupFilesDir, "backup-connection.json")), dispatcher)
        private val sessions = ProjectSessionRegistry(mockk(), mockk(), dispatcher, mockk())
        val backup = ProjectBackup(store, identities, SessionBackup(app, dispatcher), settings, dispatcher, sessions)

        init {
            storage.prepare { Result.Success(Unit) }.assertSuccess()
        }
    }
}
