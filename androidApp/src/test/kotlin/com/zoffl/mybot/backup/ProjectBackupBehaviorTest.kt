package com.zoffl.mybot.backup

import kotlinx.serialization.json.JsonObject

import kotlinx.coroutines.flow.flow

import com.zoffl.mybot.util.captureResult

import com.zoffl.mybot.fixtures.conversationSession

import android.util.AtomicFile

import android.content.Context

import io.mockk.mockk
import io.mockk.every
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.stateful.projects.ConversationSessionFactory
import org.junit.After
import org.junit.Before
import com.jcraft.jsch.JSch
import io.mockk.unmockkConstructor
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import io.mockk.coEvery
import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.assertFailure
import com.zoffl.mybot.util.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.BackupSettings
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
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

@RunWith(RobolectricTestRunner::class)
@Config(application = SessionBackupSftpTest.BackupApplication::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ProjectBackupBehaviorTest {
    @Before
    fun prepareSftpMock() { mockSftpConnection(RuntimeEnvironment.getApplication() as SessionBackupSftpTest.BackupApplication) }

    @After
    fun releaseSftpMock() { unmockkConstructor(JSch::class) }

    @Test
    fun backingUpAColdWorkspaceUsesTheSavedDestinationAndItsStableChatIdentity() = runTest {
        Fixture(testScheduler).use { fixture ->
            runCurrent()
            fixture.settings.save(BackupConnection("backup.example.test", "2222", "backup-user", "secret", "/archives")).assertSuccess()
            val source = File(fixture.storage.workspace, "notes.txt").apply { writeText("Keep these notes") }
            val identity = fixture.repository.state.value.chatSessionId.assertSuccess()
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
    }

    @Test
    fun unreadableConnectionSettingsPreventUploadAndDoNotPreventALaterBackup() = runTest {
        Fixture(testScheduler).use { fixture ->
            runCurrent()
            File(fixture.app.noBackupFilesDir, "backup-connection.json").writeText("malformed")
            assertEquals("Could not load the backup settings.", fixture.backup.run().assertFailure())
            assertTrue(fixture.app.remote.operations.isEmpty())
            assertTrue(File(fixture.app.noBackupFilesDir, "backup-connection.json").delete())
            fixture.settings.save(BackupConnection("backup.example.test", "22", "backup-user", "secret", "/archives")).assertSuccess()
            fixture.backup.run().assertSuccess()
            assertEquals(1, fixture.app.remote.files.size)
        }
    }

    @Test
    fun anUnreadableChatIdentityPreventsUploadEvenWhenTheDestinationIsValid() = runTest {
        val app = RuntimeEnvironment.getApplication() as SessionBackupSftpTest.BackupApplication
        File(app.noBackupFilesDir, "embedded-linux.json").writeText("malformed")
        Fixture(testScheduler).use { fixture ->
            runCurrent()
            fixture.settings.save(BackupConnection("backup.example.test", "22", "backup-user", "secret", "/archives")).assertSuccess()
            val failure = fixture.repository.state.value.chatSessionId.assertFailure()
            assertEquals(failure, fixture.backup.run().assertFailure())
            assertTrue(fixture.app.remote.files.isEmpty())
            assertTrue(fixture.app.remote.operations.isEmpty())
        }
    }

    private class Fixture(scheduler: TestCoroutineScheduler) {
        val app = RuntimeEnvironment.getApplication() as SessionBackupSftpTest.BackupApplication
        val storage = AgentStorage(app)
        private val dispatcher = StandardTestDispatcher(scheduler)
        private val reservations = mockk<AgentHostGateway> { coEvery { protectStorage(any()) } returns Result.Success("storage"); every { releaseStorage(any()) } returns Unit; every { prepareBackup() } returns Result.Success(Unit) }
        private val device = DeviceTestOwners(dispatcher).deviceControl
        val repository = StoredProjectRepository(ProjectStore(app, storage), ChatIdentityStore(app), storage)
        val sessions = ProjectChats(repository = repository, host = reservations, registry = ProjectSessionRegistry(createSession = mockk<ConversationSessionFactory> { every { this@mockk.invoke(any()) } answers {
                val location = firstArg<SessionLocation>()
                conversationSession(origin = location.origin, savedId = location.id, directory = location.directory, cwd = location.cwd, deviceControl = device,
            ioDispatcher = dispatcher,
            host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any()) } coAnswers {
val it = arg<String>(2)
Result.Failure("Runtime is offline")

            }
        }) } }, dispatcher = dispatcher),  dispatcher = dispatcher)
        val settings = BackupSettings(AtomicFile(File(app.noBackupFilesDir, "backup-connection.json")), dispatcher)
        val backup = ProjectBackup(sessions, repository, SessionBackup(app, dispatcher), settings)

        suspend fun <T> use(action: suspend (Fixture) -> T): T = try { action(this) } finally { close() }

        suspend fun close() { sessions.close() }
    }
}
