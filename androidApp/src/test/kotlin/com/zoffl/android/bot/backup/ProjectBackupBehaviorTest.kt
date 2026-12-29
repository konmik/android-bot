package com.zoffl.android.bot.backup

import com.zoffl.android.bot.fixtures.mockCrashReporter
import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.zoffl.android.bot.gateway.backup.BackupArchive
import com.zoffl.android.bot.gateway.backup.BackupSftp
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.projects.StoredProject
import com.zoffl.android.bot.gateway.projects.StoredProjectsSnapshot
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.BackupSettingsStore
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.backup.ProjectBackup
import com.zoffl.android.bot.stateful.backup.ProjectBackupState
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.AppVisibility
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.settings.BackupSettings
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
import io.mockk.verifyOrder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ProjectBackupBehaviorTest {
    @After fun tearDown() { unmockkConstructor(JSch::class) }

    @Test
    fun backingUpAColdWorkspaceUsesTheSavedDestinationAndItsStableChatIdentity() = runTest {
        val fixture = Fixture(testScheduler).prepare()
        fixture.settings.save(BackupConnection("backup.example.test", "2222", "backup-user", "secret", "/archives")).assertSuccess()
        val source = File(fixture.storage.workspaceDirectory(), "notes.txt").apply { writeText("Keep these notes") }
        val identity = fixture.store.ensureSessionIdForCwd("/workspace").assertSuccess()
        val name = fixture.backup.run().assertSuccess()
        assertEquals(ProjectBackupState.Saved(name), fixture.backup.state.value)
        verify { anyConstructed<JSch>().getSession("backup-user", "backup.example.test", 2222) }
        verifyOrder {
            fixture.channel.cd("/archives")
            fixture.channel.put(".$name.part")
            fixture.channel.rename(".$name.part", name)
        }
        var metadata: String? = null
        var notes: String? = null
        ZipInputStream(ByteArrayInputStream(fixture.upload.toByteArray())).use { archive ->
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
        val fixture = Fixture(testScheduler).prepare()
        File(fixture.app.noBackupFilesDir, "backup-connection.json").writeText("malformed")
        assertEquals("Could not load the backup settings.", fixture.backup.run().assertFailure())
        assertEquals(ProjectBackupState.Failed, fixture.backup.state.value)
        verify(exactly = 0) { anyConstructed<JSch>().getSession(any(), any(), any()) }
        assertTrue(File(fixture.app.noBackupFilesDir, "backup-connection.json").delete())
        fixture.settings.save(BackupConnection("backup.example.test", "22", "backup-user", "secret", "/archives")).assertSuccess()
        val name = fixture.backup.run().assertSuccess()
        assertEquals(ProjectBackupState.Saved(name), fixture.backup.state.value)
        verify(exactly = 1) { fixture.channel.rename(".$name.part", name) }
    }

    @Test
    fun failedPublicationRemovesThePartialUploadAndPreservesTheFirstFailure() = runTest {
        val fixture = Fixture(testScheduler).prepare()
        val connection = BackupConnection("backup.example.test", "22", "user", "secret", "/")
        fixture.settings.save(connection).assertSuccess()
        every { fixture.channel.rename(any(), any()) } throws IOException("rename failed")
        every { fixture.channel.rm(any()) } throws IOException("remove failed")
        assertEquals("rename failed", fixture.backup.run().assertFailure())
        assertEquals(ProjectBackupState.Failed, fixture.backup.state.value)
        verify(exactly = 1) { fixture.channel.rm(match { it.endsWith(".part") }) }
        assertFalse(fixture.app.cacheDir.listFiles().orEmpty().any { it.name.startsWith("backup-") })
    }

    @Test
    fun cancellationDuringTransferRemovesBothTemporaryFilesBeforePublication() = runTest {
        val fixture = Fixture(testScheduler).prepare()
        fixture.settings.save(BackupConnection("backup.example.test", "22", "user", "secret", "/")).assertSuccess()
        val transfer = async(start = CoroutineStart.LAZY) { fixture.backup.run() }
        every { fixture.channel.put(any<String>()) } answers {
            transfer.cancel()
            fixture.upload
        }
        transfer.start()
        transfer.join()
        assertTrue(transfer.isCancelled)
        assertEquals(ProjectBackupState.Idle, fixture.backup.state.value)
        verify(exactly = 0) { fixture.channel.rename(any(), any()) }
        verify(exactly = 1) { fixture.channel.rm(any()) }
        assertFalse(fixture.app.cacheDir.listFiles().orEmpty().any { it.name.startsWith("backup-") })
    }

    @Test
    fun requiredLocalCleanupCanFailAfterPublication() = runTest {
        val fixture = Fixture(testScheduler).prepare()
        val connection = BackupConnection("backup.example.test", "22", "user", "secret", "/")
        fixture.settings.save(connection).assertSuccess()
        val archive = fixture.archive.create().assertSuccess()
        try {
            val archives = mockk<BackupArchive> {
                coEvery { create() } returns Result.Success(archive)
                coEvery { remove(archive) } returns Result.Failure("Could not remove the backup file.")
            }
            val backup = fixture.backupUsing(archives)
            assertEquals("Could not remove the backup file.", backup.run().assertFailure())
            assertEquals(ProjectBackupState.Failed, backup.state.value)
            verify(exactly = 1) { fixture.channel.rename(".${archive.name}.part", archive.name) }
        } finally {
            assertTrue(File(fixture.app.cacheDir, archive.name).delete())
        }
    }

    @Test
    fun reopeningTransportRemembersTheKeyForTheSavedEndpoint() = runTest {
        val fixture = Fixture(testScheduler).prepare()
        fixture.settings.save(BackupConnection("backup.example.test", "22", "user", "secret", "/")).assertSuccess()
        fixture.backup.run().assertSuccess()
        val file = File(fixture.app.noBackupFilesDir, "backup-known-hosts")
        val original = "backup.example.test ssh-ed25519 ${fixture.key.key}\n"
        assertEquals(original, file.readText())
        val reopened = Fixture(testScheduler).prepare()
        reopened.backup.run().assertSuccess()
        verify { reopened.session.setConfig("StrictHostKeyChecking", "yes") }
        verify { reopened.session.setConfig("PreferredAuthentications", "password,keyboard-interactive") }
        assertEquals(original, file.readText())
    }

    @Test
    fun existingOpenSshTrustRejectsAChangedServerKeyBeforeUploading() = runTest {
        val fixture = Fixture(testScheduler).prepare()
        fixture.settings.save(BackupConnection("backup.example.test", "2222", "user", "secret", "/")).assertSuccess()
        val known = File(fixture.app.noBackupFilesDir, "backup-known-hosts")
        val original = "[backup.example.test]:2222 ssh-ed25519 ${fixture.key.key}\n"
        known.writeText(original)
        every { fixture.session.hostKey } returns serverKey(2)
        assertEquals("The backup server key changed.", fixture.backup.run().assertFailure())
        verify { fixture.session.setConfig("StrictHostKeyChecking", "yes") }
        verify(exactly = 0) { fixture.session.openChannel("sftp") }
        assertEquals(original, known.readText())
    }

    @Test
    fun invalidMetadataLeavesNoArchiveInCache() = runTest {
        val fixture = Fixture(testScheduler).prepare()
        val invalidFolders = listOf("", ".", "..", "nested/notes", "nested\\notes", "C:notes", "\u0001notes")
        for (folder in invalidFolders) {
            fixture.store.save(StoredProjectsSnapshot(listOf(StoredProject("Notes", folder)))).assertSuccess()
            fixture.archive.create().assertFailure()
            assertFalse(fixture.app.cacheDir.listFiles().orEmpty().any { it.name.startsWith("backup-") })
        }
        fixture.store.save(StoredProjectsSnapshot(selectedFolder = "../notes")).assertSuccess()
        fixture.archive.create().assertFailure()
        fixture.store.save(StoredProjectsSnapshot(listOf(StoredProject("Notes", "notes", "../session")))).assertSuccess()
        fixture.archive.create().assertFailure()
        assertFalse(fixture.app.cacheDir.listFiles().orEmpty().any { it.name.startsWith("backup-") })

        fixture.store.save(StoredProjectsSnapshot(listOf(StoredProject("Notes", "n")), selectedFolder = "n")).assertSuccess()
        val output = fixture.archive.create().assertSuccess()
        try {
            ZipInputStream(File(fixture.app.cacheDir, output.name).inputStream()).use { assertEquals("projects.json", it.nextEntry.name) }
        } finally {
            fixture.archive.remove(output).assertSuccess()
        }
    }

    @Test
    fun anInvalidSourceLeavesNoArchiveInCache() = runTest {
        val fixture = Fixture(testScheduler).prepare()
        val source = fixture.storage.workspaceDirectory()
        assertTrue(source.delete())
        source.writeText("Blocked workspace")
        fixture.archive.create().assertFailure()
        assertFalse(fixture.app.cacheDir.listFiles().orEmpty().any { it.name.startsWith("backup-") })

        assertTrue(source.delete())
        val output = fixture.archive.create().assertSuccess()
        fixture.archive.remove(output).assertSuccess()
        assertFalse(File(fixture.app.cacheDir, output.name).exists())
    }

    @Test
    fun sessionCredentialCopiesAreExcludedWhileConversationAndWorkspaceFilesAreKept() = runTest {
        val fixture = Fixture(testScheduler).prepare()
        val session = File(fixture.storage.sessionsDirectory(), "session").apply { mkdir() }
        listOf("auth.json", "auth.json.tmp", "search.json~").forEach { File(session, it).writeText("credential") }
        File(session, "conversation.jsonl").writeText("session history")
        File(fixture.storage.workspaceDirectory(), "auth.json").writeText("ordinary workspace file")
        val output = fixture.archive.create().assertSuccess()
        try {
            val files = ZipInputStream(File(fixture.app.cacheDir, output.name).inputStream()).use { archive ->
                generateSequence { archive.nextEntry }.filterNot { it.isDirectory }.map { it.name }.toSet()
            }
            assertEquals(setOf("projects.json", "sessions/session/conversation.jsonl", "workspace/auth.json"), files)
        } finally {
            fixture.archive.remove(output).assertSuccess()
        }
    }

    private class Fixture(scheduler: TestCoroutineScheduler) {
        val app: Application = RuntimeEnvironment.getApplication()
        private val dispatcher = StandardTestDispatcher(scheduler)
        val storage = AgentStorage(app, mockDispatchers(dispatcher))
        val store = ProjectStore(app, storage, mockDispatchers(dispatcher))
        val archive = BackupArchive(app, storage, store, mockDispatchers(dispatcher))
        val settingsStore = BackupSettingsStore(app, mockDispatchers(dispatcher))
        val settings = BackupSettings(settingsStore, mockDispatchers())
        val lock = ProjectLock(mockDispatchers())
        val sessions = ProjectSessionRegistry(mockk(), mockk(), store, mockDispatchers(dispatcher), lock, AppVisibility(mockDispatchers(dispatcher)))
        val upload = ByteArrayOutputStream()
        val key = serverKey(1)
        val channel = mockk<ChannelSftp>(relaxUnitFun = true) {
            every { put(any<String>()) } returns upload
        }
        val session = mockk<Session>(relaxUnitFun = true) {
            every { hostKey } returns key
            every { openChannel("sftp") } returns channel
        }
        fun backupUsing(archives: BackupArchive) = ProjectBackup(settings, lock, sessions, archives, BackupSftp(app, mockDispatchers(dispatcher)), mockDispatchers(), mockCrashReporter())
        val backup = backupUsing(archive)

        init {
            unmockkConstructor(JSch::class)
            mockkConstructor(JSch::class)
            every { anyConstructed<JSch>().setKnownHosts(any<InputStream>()) } answers { callOriginal() }
            every { anyConstructed<JSch>().hostKeyRepository } answers { callOriginal() }
            every { anyConstructed<JSch>().instanceLogger } answers { callOriginal() }
            every { anyConstructed<JSch>().getSession(any(), any(), any()) } returns session
        }

        suspend fun prepare(): Fixture {
            storage.prepare().assertSuccess()
            return this
        }
    }
}

private fun serverKey(value: Byte): HostKey {
    val type = "ssh-ed25519".encodeToByteArray()
    val wire = byteArrayOf(0, 0, 0, type.size.toByte()) + type + byteArrayOf(0, 0, 0, 32) + ByteArray(32) { value }
    return HostKey("backup.example.test", wire)
}
