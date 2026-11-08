package com.zoffl.mybot.backup

import android.content.Context

import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import org.junit.Before
import org.junit.After
import android.app.Application
import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.gateway.settings.BackupConnection
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.backup.SessionBackup

@RunWith(RobolectricTestRunner::class)
@Config(application = SessionBackupSftpTest.BackupApplication::class)
@OptIn(ExperimentalCoroutinesApi::class)
class SessionBackupSftpTest {
    private var remote
        get() = (RuntimeEnvironment.getApplication() as BackupApplication).remote
        set(value) { (RuntimeEnvironment.getApplication() as BackupApplication).remote = value }

    @Before
    fun prepareSftpMock() { mockSftpConnection(RuntimeEnvironment.getApplication() as BackupApplication) }

    @After
    fun releaseSftpMock() { unmockkConstructor(JSch::class) }

    @Test
    fun successfulUploadPublishesAnArchiveContainingUserDataWithoutSecrets() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val storage = AgentStorage(app)
        val conversation = File(storage.sessions, "chat/messages.json").apply { parentFile!!.mkdirs(); writeText("conversation history") }
        File(storage.sessions, "chat/auth.json").writeText("provider secret")
        File(storage.projects, "demo/source.txt").apply { parentFile!!.mkdirs(); writeText("project source") }
        File(storage.workspace, "notes.txt").apply { parentFile!!.mkdirs(); writeText("workspace notes") }
        File(storage.home, "credentials").apply { parentFile!!.mkdirs(); writeText("home secret") }
        val project = Project("demo-id", "Demo", "demo", "project-chat")
        val projects = ProjectsState(projects = listOf(project), selectedId = project.id)
        val name = SessionBackup(app, StandardTestDispatcher(testScheduler))
            .upload(connection(), projects, "chat").assertSuccess()

        assertTrue(name.startsWith("backup-") && name.endsWith(".zip"))
        assertEquals(setOf(name), remote.files.keys)
        assertEquals(listOf("put:$name.part", "rename:$name.part:$name"), remote.operations)
        assertEquals("/archives", remote.folder)
        val contents = archiveContents(remote.files.getValue(name))
        assertEquals("conversation history", contents.getValue("sessions/chat/messages.json").decodeToString())
        assertEquals("project source", contents.getValue("projects/demo/source.txt").decodeToString())
        assertEquals("workspace notes", contents.getValue("workspace/notes.txt").decodeToString())
        assertFalse(contents.keys.any { "auth.json" in it || it.startsWith("home/") })
        val metadata = appJson.parseToJsonElement(contents.getValue("projects.json").decodeToString()).jsonObject
        assertEquals("demo-id", metadata.getValue("selectedId").jsonPrimitive.content)
        assertEquals("chat", metadata.getValue("defaultSessionId").jsonPrimitive.content)
        assertEquals("conversation history", conversation.readText())
        assertTrue(app.cacheDir.listFiles()!!.none { it.name.startsWith("backup-") })
        assertEquals("backup.example.test", remote.host)
        assertEquals(22, remote.port)
        assertEquals("backup-user", remote.username)
        assertArrayEquals("test-password".toByteArray(), remote.password)
        val session = checkNotNull(remote.session)
        assertEquals("ask", session.getConfig("StrictHostKeyChecking"))
        assertEquals("password,keyboard-interactive", session.getConfig("PreferredAuthentications"))
        assertEquals(30_000, session.timeout)
        assertEquals(listOf(30_000), remote.sessionTimeouts)
        assertEquals(listOf(30_000), remote.channelTimeouts)
        assertEquals("sftp", remote.channelType)
        assertTrue(remote.sessionDisconnected)
        assertTrue(remote.channelDisconnected)
    }

    @Test
    fun aCancelledQueuedUploadDoesNotCreateAnArchiveAndLaterUploadsStillComplete() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val backup = SessionBackup(app, StandardTestDispatcher(testScheduler))
        val first = async(start = CoroutineStart.UNDISPATCHED) { backup.upload(connection(), ProjectsState(), "first") }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { backup.upload(connection(), ProjectsState(), "cancelled") }
        cancelled.cancel()
        val firstName = first.await().assertSuccess()
        val nextName = backup.upload(connection(), ProjectsState(), "next").assertSuccess()
        assertTrue(cancelled.isCancelled)
        assertEquals(setOf(firstName, nextName), remote.files.keys)
        val sessions = remote.files.values.map {
            appJson.parseToJsonElement(archiveContents(it).getValue("projects.json").decodeToString())
                .jsonObject.getValue("defaultSessionId").jsonPrimitive.content
        }
        assertEquals(listOf("first", "next"), sessions)
        assertEquals(listOf("put:$firstName.part", "rename:$firstName.part:$firstName",
            "put:$nextName.part", "rename:$nextName.part:$nextName"), remote.operations)
        assertTrue(app.cacheDir.listFiles()!!.none { it.name.startsWith("backup-") })
    }

    @Test
    fun connectionAndDirectoryFailuresCloseAcquiredResourcesWithoutUploading() = runTest {
        val app = RuntimeEnvironment.getApplication()
        for (failure in listOf(Failure.SessionConnect, Failure.OpenChannel, Failure.ChannelConnect, Failure.Directory)) {
            remote = RemoteSftp(failures = setOf(failure))
            SessionBackup(app, StandardTestDispatcher(testScheduler)).upload(connection(), ProjectsState()).assertFailure()
            assertTrue(remote.files.isEmpty())
            assertTrue(remote.operations.isEmpty())
            assertTrue(remote.sessionDisconnected)
            if (failure == Failure.Directory) assertTrue(remote.channelDisconnected)
            assertTrue(app.cacheDir.listFiles()!!.none { it.name.startsWith("backup-") })
        }
    }

    @Test
    fun uploadAndRenameFailuresRemovePartialFilesAndKeepOriginalData() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val source = File(AgentStorage(app).workspace, "keep.txt").apply { parentFile!!.mkdirs(); writeText("keep this") }
        for (failure in listOf(Failure.Upload, Failure.Rename)) {
            remote = RemoteSftp(failures = setOf(failure))
            assertEquals("Could not upload the backup.", SessionBackup(app, StandardTestDispatcher(testScheduler))
                .upload(connection(), ProjectsState()).assertFailure())
            assertTrue(remote.operations.first().startsWith("put:backup-"))
            val temporary = remote.operations.first().removePrefix("put:")
            assertTrue(temporary.endsWith(".zip.part"))
            assertEquals("rm:$temporary", remote.operations.last())
            assertTrue(remote.files.isEmpty())
            assertEquals("keep this", source.readText())
            assertTrue(remote.sessionDisconnected)
            assertTrue(remote.channelDisconnected)
            assertTrue(app.cacheDir.listFiles()!!.none { it.name.startsWith("backup-") })
        }
    }

    @Test
    fun failedPartialCleanupDoesNotPublishAnArchiveOrLeaveTheConnectionOpen() = runTest {
        val app = RuntimeEnvironment.getApplication()
        remote.failures = setOf(Failure.Upload, Failure.Remove)
        SessionBackup(app, StandardTestDispatcher(testScheduler)).upload(connection(), ProjectsState()).assertFailure()
        assertEquals(1, remote.files.size)
        assertTrue(remote.files.keys.single().endsWith(".zip.part"))
        assertTrue(remote.operations.last().startsWith("rm:"))
        assertTrue(remote.sessionDisconnected)
        assertTrue(remote.channelDisconnected)
        assertTrue(app.cacheDir.listFiles()!!.none { it.name.startsWith("backup-") })
    }

    @Test
    fun authenticationDeclinesInteractivePromptsAndOnlyTrustsAnUnrecordedHost() = runTest {
        val app = RuntimeEnvironment.getApplication()
        for (port in listOf(22, 2222)) {
            remote = RemoteSftp()
            SessionBackup(app, StandardTestDispatcher(testScheduler))
                .upload(connection().copy(port = port.toString()), ProjectsState()).assertSuccess()
            val info = checkNotNull(remote.session).userInfo
            assertNotNull(info)
            assertEquals("test-password", info.password)
            assertEquals(null, info.passphrase)
            assertFalse(info.promptPassword("Password"))
            assertFalse(info.promptPassphrase("Passphrase"))
            info.showMessage("Remote notice")
            val repository = checkNotNull(remote.client).hostKeyRepository
            val host = if (port == 22) "backup.example.test" else "[backup.example.test]:$port"
            repository.remove("backup.example.test", null)
            repository.remove(host, null)
            assertTrue(info.promptYesNo("Trust this host?"))
            repository.add(HostKey(host, HostKey.SSHRSA, byteArrayOf(1, 2, 3)), null)
            assertFalse(info.promptYesNo("Replace this host key?"))
            assertEquals(port, remote.port)
        }
    }

    private fun connection() = BackupConnection("backup.example.test", "22", "backup-user", "test-password", "/archives")

    private fun archiveContents(bytes: ByteArray): Map<String, ByteArray> = ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
        buildMap {
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) put(entry.name, zip.readBytes())
            }
        }
    }

    class BackupApplication : Application() {
        var remote = RemoteSftp()
    }

    enum class Failure { SessionConnect, OpenChannel, ChannelConnect, Directory, Upload, Rename, Remove }

    class RemoteSftp(var failures: Set<Failure> = emptySet()) {
        var client: JSch? = null
        var session: Session? = null
        var host = ""
        var port = 0
        var username = ""
        var password: ByteArray? = null
        var channelType = ""
        var folder = ""
        val sessionTimeouts = mutableListOf<Int>()
        val channelTimeouts = mutableListOf<Int>()
        val operations = mutableListOf<String>()
        val files = mutableMapOf<String, ByteArray>()
        var sessionDisconnected = false
        var channelDisconnected = false
    }

}

fun mockSftpConnection(app: SessionBackupSftpTest.BackupApplication) {
        val client = JSch()
        mockkConstructor(JSch::class)
        every { anyConstructed<JSch>().hostKeyRepository } returns client.hostKeyRepository
        every { anyConstructed<JSch>().getSession(any<String>(), any<String>(), any<Int>()) } answers {
            app.remote.client = client
            app.remote.username = firstArg()
            app.remote.host = secondArg()
            app.remote.port = thirdArg()
            val session = spyk(client.getSession(firstArg<String>(), secondArg<String>(), thirdArg<Int>())) {
                every { setPassword(any<ByteArray>()) } answers { app.remote.password = firstArg<ByteArray>().copyOf() }
                every { connect(any<Int>()) } answers {
                    app.remote.sessionTimeouts.add(firstArg())
                    if (SessionBackupSftpTest.Failure.SessionConnect in app.remote.failures) throw JSchException("Connection refused")
                }
                every { disconnect() } answers { app.remote.sessionDisconnected = true }
                every { openChannel(any()) } answers {
                    app.remote.channelType = firstArg()
                    if (SessionBackupSftpTest.Failure.OpenChannel in app.remote.failures) throw JSchException("Channel unavailable")
                    mockk<ChannelSftp> {
                        every { connect(any<Int>()) } answers {
                            app.remote.channelTimeouts.add(firstArg())
                            if (SessionBackupSftpTest.Failure.ChannelConnect in app.remote.failures) throw JSchException("Channel connection refused")
                        }
                        every { disconnect() } answers { app.remote.channelDisconnected = true }
                        every { cd(any()) } answers {
                            app.remote.folder = firstArg()
                            if (SessionBackupSftpTest.Failure.Directory in app.remote.failures) throw SftpException(ChannelSftp.SSH_FX_FAILURE, "Directory unavailable")
                        }
                        every { put(any<InputStream>(), any<String>()) } answers {
                            val destination = secondArg<String>()
                            app.remote.operations.add("put:$destination")
                            val bytes = firstArg<InputStream>().readBytes()
                            app.remote.files[destination] = if (SessionBackupSftpTest.Failure.Upload in app.remote.failures) bytes.take(12).toByteArray() else bytes
                            if (SessionBackupSftpTest.Failure.Upload in app.remote.failures) throw SftpException(ChannelSftp.SSH_FX_FAILURE, "Upload interrupted")
                        }
                        every { rename(any(), any()) } answers {
                            val source = firstArg<String>()
                            val destination = secondArg<String>()
                            app.remote.operations.add("rename:$source:$destination")
                            if (SessionBackupSftpTest.Failure.Rename in app.remote.failures) throw SftpException(ChannelSftp.SSH_FX_FAILURE, "Rename refused")
                            app.remote.files[destination] = checkNotNull(app.remote.files.remove(source))
                        }
                        every { rm(any()) } answers {
                            val path = firstArg<String>()
                            app.remote.operations.add("rm:$path")
                            if (SessionBackupSftpTest.Failure.Remove in app.remote.failures) throw SftpException(ChannelSftp.SSH_FX_FAILURE, "Removal refused")
                            app.remote.files.remove(path)
                            Unit
                        }
                    }
                }
            }
            app.remote.session = session
            session
        }
}
