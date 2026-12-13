package com.zoffl.mybot.backup

import android.app.Application
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.zoffl.mybot.gateway.backup.BackupArchive
import com.zoffl.mybot.gateway.backup.BackupFiles
import com.zoffl.mybot.gateway.backup.BackupSftp
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.BackupSettingsStore
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.backup.ProjectBackup
import com.zoffl.mybot.stateful.backup.ProjectBackupState
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import io.mockk.every
import io.mockk.mockk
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
    @Test
    fun backingUpAColdWorkspaceUsesTheSavedDestinationAndItsStableChatIdentity() = runTest {
        val fixture = Fixture(testScheduler)
        fixture.settings.save(BackupConnection("backup.example.test", "2222", "backup-user", "secret", "/archives")).assertSuccess()
        val source = File(fixture.storage.workspace, "notes.txt").apply { writeText("Keep these notes") }
        val identity = fixture.identities.current().assertSuccess()
        val name = fixture.backup.run().assertSuccess()
        assertEquals(ProjectBackupState.Saved(name), fixture.backup.state.value)
        verify { fixture.ssh.getSession("backup-user", "backup.example.test", 2222) }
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
        val fixture = Fixture(testScheduler)
        File(fixture.app.noBackupFilesDir, "backup-connection.json").writeText("malformed")
        assertEquals("Could not load the backup settings.", fixture.backup.run().assertFailure())
        assertEquals(ProjectBackupState.Failed(null), fixture.backup.state.value)
        verify(exactly = 0) { fixture.ssh.getSession(any(), any(), any()) }
        assertTrue(File(fixture.app.noBackupFilesDir, "backup-connection.json").delete())
        fixture.settings.save(BackupConnection("backup.example.test", "22", "backup-user", "secret", "/archives")).assertSuccess()
        val name = fixture.backup.run().assertSuccess()
        assertEquals(ProjectBackupState.Saved(name), fixture.backup.state.value)
        verify(exactly = 1) { fixture.channel.rename(".$name.part", name) }
    }

    @Test
    fun failedPublicationRemovesThePartialUploadAndPreservesTheFirstFailure() = runTest {
        val fixture = Fixture(testScheduler)
        val connection = BackupConnection("backup.example.test", "22", "user", "secret", "/")
        fixture.settings.save(connection).assertSuccess()
        every { fixture.channel.rename(any(), any()) } throws IOException("rename failed")
        every { fixture.channel.rm(any()) } throws IOException("remove failed")
        assertEquals("rename failed", fixture.backup.run().assertFailure())
        assertEquals(ProjectBackupState.Failed(connection), fixture.backup.state.value)
        verify(exactly = 1) { fixture.channel.rm(match { it.endsWith(".part") }) }
        assertFalse(fixture.app.cacheDir.listFiles().orEmpty().any { it.name.startsWith("backup-") })
    }

    @Test
    fun cancellationDuringTransferRemovesBothTemporaryFilesBeforePublication() = runTest {
        val fixture = Fixture(testScheduler)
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
        val fixture = Fixture(testScheduler)
        val connection = BackupConnection("backup.example.test", "22", "user", "secret", "/")
        fixture.settings.save(connection).assertSuccess()
        val archive = File.createTempFile("backup-", ".zip", fixture.app.cacheDir)
        try {
            val files = mockk<BackupFiles> {
                every { create() } returns Result.Success(archive)
                every { remove(archive) } returns Result.Failure("Could not remove the backup file.")
            }
            val backup = fixture.backupUsing(files)
            assertEquals("Could not remove the backup file.", backup.run().assertFailure())
            assertEquals(ProjectBackupState.Failed(connection), backup.state.value)
            verify(exactly = 1) { fixture.channel.rename(".${archive.name}.part", archive.name) }
        } finally {
            assertTrue(archive.delete())
        }
    }

    @Test
    fun reopeningTransportRemembersTheKeyForTheSavedEndpoint() = runTest {
        val fixture = Fixture(testScheduler)
        fixture.settings.save(BackupConnection("backup.example.test", "22", "user", "secret", "/")).assertSuccess()
        fixture.backup.run().assertSuccess()
        val file = File(fixture.app.noBackupFilesDir, "backup-known-hosts")
        val original = "backup.example.test ssh-ed25519 ${fixture.key.key}\n"
        assertEquals(original, file.readText())
        val reopened = Fixture(testScheduler)
        reopened.backup.run().assertSuccess()
        verify { reopened.session.setConfig("StrictHostKeyChecking", "yes") }
        verify { reopened.session.setConfig("PreferredAuthentications", "password,keyboard-interactive") }
        assertEquals(original, file.readText())
    }

    @Test
    fun existingOpenSshTrustRejectsAChangedServerKeyBeforeUploading() = runTest {
        val fixture = Fixture(testScheduler)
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
    fun invalidMetadataLeavesTheExistingArchiveIntact() = runTest {
        val fixture = Fixture(testScheduler)
        val marker = "Existing archive"
        val output = File(fixture.app.cacheDir, "backup.zip").apply { writeText(marker) }
        val invalidFolders = listOf("", ".", "..", "nested/notes", "nested\\notes", "C:notes", "\u0001notes")
        for (folder in invalidFolders) {
            fixture.store.save(ProjectsState(listOf(Project("Notes", folder)))).assertSuccess()
            fixture.archive.write(output).assertFailure()
            assertEquals(marker, output.readText())
        }
        fixture.store.save(ProjectsState(selectedFolder = "../notes")).assertSuccess()
        fixture.archive.write(output).assertFailure()
        fixture.store.save(ProjectsState(listOf(Project("Notes", "notes", "../session")))).assertSuccess()
        fixture.archive.write(output).assertFailure()
        assertEquals(marker, output.readText())

        fixture.store.save(ProjectsState(listOf(Project("Notes", "n")), selectedFolder = "n")).assertSuccess()
        fixture.archive.write(output).assertSuccess()
        ZipInputStream(output.inputStream()).use { assertEquals("projects.json", it.nextEntry.name) }
    }

    @Test
    fun anInvalidDestinationOrSourceCannotReplaceTheArchive() = runTest {
        val fixture = Fixture(testScheduler)
        val marker = "Existing output"
        val external = File(fixture.app.filesDir, "external.zip").apply { writeText(marker) }
        fixture.archive.write(external).assertFailure()
        assertEquals(marker, external.readText())
        fixture.archive.write(File(fixture.app.cacheDir, "missing.zip")).assertFailure()
        fixture.archive.write(File(fixture.app.cacheDir, "directory").apply { mkdir() }).assertFailure()

        val output = File(fixture.app.cacheDir, "backup.zip").apply { writeText(marker) }
        val source = fixture.storage.workspace
        assertTrue(source.delete())
        source.writeText("Blocked workspace")
        fixture.archive.write(output).assertFailure()
        assertEquals(marker, output.readText())
        assertFalse(fixture.app.cacheDir.listFiles().orEmpty().any { it.name.startsWith("backup-stage-") })

        assertTrue(source.delete())
        fixture.archive.write(output).assertSuccess()
    }

    @Test
    fun sessionCredentialCopiesAreExcludedWhileConversationAndWorkspaceFilesAreKept() = runTest {
        val fixture = Fixture(testScheduler)
        val session = File(fixture.storage.sessions, "session").apply { mkdir() }
        listOf("auth.json", "auth.json.tmp", "search.json~").forEach { File(session, it).writeText("credential") }
        File(session, "conversation.jsonl").writeText("session history")
        File(fixture.storage.workspace, "auth.json").writeText("ordinary workspace file")
        val output = File(fixture.app.cacheDir, "backup.zip").apply { createNewFile() }
        fixture.archive.write(output).assertSuccess()

        val files = ZipInputStream(output.inputStream()).use { archive ->
            generateSequence { archive.nextEntry }.filterNot { it.isDirectory }.map { it.name }.toSet()
        }
        assertEquals(setOf("projects.json", "sessions/session/conversation.jsonl", "workspace/auth.json"), files)
    }

    private class Fixture(scheduler: TestCoroutineScheduler) {
        val app: Application = RuntimeEnvironment.getApplication()
        val storage = AgentStorage(app)
        private val dispatcher = StandardTestDispatcher(scheduler)
        val store = ProjectStore(app, storage)
        val identities = ChatIdentityStore(app)
        val archive = BackupArchive(app, storage, store, identities, dispatcher)
        val settingsStore = BackupSettingsStore(app, dispatcher)
        val settings = BackupSettings(settingsStore)
        private val sessions = ProjectSessionRegistry(mockk(), dispatcher, mockk())
        val upload = ByteArrayOutputStream()
        val key = serverKey(1)
        val channel = mockk<ChannelSftp>(relaxUnitFun = true) {
            every { put(any<String>()) } returns upload
        }
        val session = mockk<Session>(relaxUnitFun = true) {
            every { hostKey } returns key
            every { openChannel("sftp") } returns channel
        }
        private val trust = JSch()
        val ssh = mockk<JSch> {
            every { setKnownHosts(any<InputStream>()) } answers { trust.setKnownHosts(firstArg<InputStream>()) }
            every { hostKeyRepository } answers { trust.hostKeyRepository }
            every { getSession(any(), any(), any()) } returns session
        }
        fun backupUsing(files: BackupFiles) = ProjectBackup(settings, sessions, files,
            archive, BackupSftp(app, ssh, dispatcher), dispatcher)
        val backup = backupUsing(BackupFiles(app))

        init {
            storage.prepare { Result.Success(Unit) }.assertSuccess()
        }
    }
}

private fun serverKey(value: Byte): HostKey {
    val type = "ssh-ed25519".encodeToByteArray()
    val wire = byteArrayOf(0, 0, 0, type.size.toByte()) + type + byteArrayOf(0, 0, 0, 32) + ByteArray(32) { value }
    return HostKey("backup.example.test", wire)
}
