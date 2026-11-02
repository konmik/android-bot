package com.zoffl.mybot.backup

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
import com.zoffl.mybot.serialization.appJson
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers.ClassParameter
import com.zoffl.mybot.gateway.backup.SessionBackup

@RunWith(RobolectricTestRunner::class)
@Config(application = SessionBackupSftpTest.BackupApplication::class,
    instrumentedPackages = ["com.jcraft.jsch"],
    shadows = [SessionBackupSftpTest.JschShadow::class, SessionBackupSftpTest.SessionShadow::class,
        SessionBackupSftpTest.ChannelShadow::class, SessionBackupSftpTest.SftpShadow::class])
@OptIn(ExperimentalCoroutinesApi::class)
class SessionBackupSftpTest {
    @Test
    fun successfulUploadPublishesAnArchiveContainingUserDataWithoutSecrets() = runTest {
        val app = RuntimeEnvironment.getApplication() as BackupApplication
        val storage = AgentStorage(app.filesDir)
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
        assertEquals(setOf(name), app.remote.files.keys)
        assertEquals(listOf("put:$name.part", "rename:$name.part:$name"), app.remote.operations)
        assertEquals("/archives", app.remote.folder)
        val contents = archiveContents(app.remote.files.getValue(name))
        assertEquals("conversation history", contents.getValue("sessions/chat/messages.json").decodeToString())
        assertEquals("project source", contents.getValue("projects/demo/source.txt").decodeToString())
        assertEquals("workspace notes", contents.getValue("workspace/notes.txt").decodeToString())
        assertFalse(contents.keys.any { "auth.json" in it || it.startsWith("home/") })
        val metadata = appJson.parseToJsonElement(contents.getValue("projects.json").decodeToString()).jsonObject
        assertEquals("demo-id", metadata.getValue("selectedId").jsonPrimitive.content)
        assertEquals("chat", metadata.getValue("defaultSessionId").jsonPrimitive.content)
        assertEquals("conversation history", conversation.readText())
        assertTrue(app.cacheDir.listFiles()!!.none { it.name.startsWith("backup-") })
        assertEquals("backup.example.test", app.remote.host)
        assertEquals(22, app.remote.port)
        assertEquals("backup-user", app.remote.username)
        assertArrayEquals("test-password".toByteArray(), app.remote.password)
        val session = checkNotNull(app.remote.session)
        assertEquals("ask", session.getConfig("StrictHostKeyChecking"))
        assertEquals("password,keyboard-interactive", session.getConfig("PreferredAuthentications"))
        assertEquals(30_000, session.timeout)
        assertEquals(listOf(30_000), app.remote.sessionTimeouts)
        assertEquals(listOf(30_000), app.remote.channelTimeouts)
        assertEquals("sftp", app.remote.channelType)
        assertTrue(app.remote.sessionDisconnected)
        assertTrue(app.remote.channelDisconnected)
    }

    @Test
    fun aCancelledQueuedUploadDoesNotCreateAnArchiveAndLaterUploadsStillComplete() = runTest {
        val app = RuntimeEnvironment.getApplication() as BackupApplication
        val backup = SessionBackup(app, StandardTestDispatcher(testScheduler))
        val first = async(start = CoroutineStart.UNDISPATCHED) { backup.upload(connection(), ProjectsState(), "first") }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { backup.upload(connection(), ProjectsState(), "cancelled") }
        cancelled.cancel()
        val firstName = first.await().assertSuccess()
        val nextName = backup.upload(connection(), ProjectsState(), "next").assertSuccess()
        assertTrue(cancelled.isCancelled)
        assertEquals(setOf(firstName, nextName), app.remote.files.keys)
        val sessions = app.remote.files.values.map {
            appJson.parseToJsonElement(archiveContents(it).getValue("projects.json").decodeToString())
                .jsonObject.getValue("defaultSessionId").jsonPrimitive.content
        }
        assertEquals(listOf("first", "next"), sessions)
        assertEquals(listOf("put:$firstName.part", "rename:$firstName.part:$firstName",
            "put:$nextName.part", "rename:$nextName.part:$nextName"), app.remote.operations)
        assertTrue(app.cacheDir.listFiles()!!.none { it.name.startsWith("backup-") })
    }

    @Test
    fun connectionAndDirectoryFailuresCloseAcquiredResourcesWithoutUploading() = runTest {
        val app = RuntimeEnvironment.getApplication() as BackupApplication
        for (failure in listOf(Failure.SessionConnect, Failure.OpenChannel, Failure.ChannelConnect, Failure.Directory)) {
            app.remote = RemoteSftp(failures = setOf(failure))
            SessionBackup(app, StandardTestDispatcher(testScheduler)).upload(connection(), ProjectsState()).assertFailure()
            assertTrue(app.remote.files.isEmpty())
            assertTrue(app.remote.operations.isEmpty())
            assertTrue(app.remote.sessionDisconnected)
            if (failure == Failure.Directory) assertTrue(app.remote.channelDisconnected)
            assertTrue(app.cacheDir.listFiles()!!.none { it.name.startsWith("backup-") })
        }
    }

    @Test
    fun uploadAndRenameFailuresRemovePartialFilesAndKeepOriginalData() = runTest {
        val app = RuntimeEnvironment.getApplication() as BackupApplication
        val source = File(AgentStorage(app.filesDir).workspace, "keep.txt").apply { parentFile!!.mkdirs(); writeText("keep this") }
        for (failure in listOf(Failure.Upload, Failure.Rename)) {
            app.remote = RemoteSftp(failures = setOf(failure))
            assertEquals("Could not upload the backup.", SessionBackup(app, StandardTestDispatcher(testScheduler))
                .upload(connection(), ProjectsState()).assertFailure())
            assertTrue(app.remote.operations.first().startsWith("put:backup-"))
            val temporary = app.remote.operations.first().removePrefix("put:")
            assertTrue(temporary.endsWith(".zip.part"))
            assertEquals("rm:$temporary", app.remote.operations.last())
            assertTrue(app.remote.files.isEmpty())
            assertEquals("keep this", source.readText())
            assertTrue(app.remote.sessionDisconnected)
            assertTrue(app.remote.channelDisconnected)
            assertTrue(app.cacheDir.listFiles()!!.none { it.name.startsWith("backup-") })
        }
    }

    @Test
    fun failedPartialCleanupDoesNotPublishAnArchiveOrLeaveTheConnectionOpen() = runTest {
        val app = RuntimeEnvironment.getApplication() as BackupApplication
        app.remote.failures = setOf(Failure.Upload, Failure.Remove)
        SessionBackup(app, StandardTestDispatcher(testScheduler)).upload(connection(), ProjectsState()).assertFailure()
        assertEquals(1, app.remote.files.size)
        assertTrue(app.remote.files.keys.single().endsWith(".zip.part"))
        assertTrue(app.remote.operations.last().startsWith("rm:"))
        assertTrue(app.remote.sessionDisconnected)
        assertTrue(app.remote.channelDisconnected)
        assertTrue(app.cacheDir.listFiles()!!.none { it.name.startsWith("backup-") })
    }

    @Test
    fun authenticationDeclinesInteractivePromptsAndOnlyTrustsAnUnrecordedHost() = runTest {
        val app = RuntimeEnvironment.getApplication() as BackupApplication
        for (port in listOf(22, 2222)) {
            app.remote = RemoteSftp()
            SessionBackup(app, StandardTestDispatcher(testScheduler))
                .upload(connection().copy(port = port.toString()), ProjectsState()).assertSuccess()
            val info = checkNotNull(app.remote.session).userInfo
            assertNotNull(info)
            assertEquals("test-password", info.password)
            assertEquals(null, info.passphrase)
            assertFalse(info.promptPassword("Password"))
            assertFalse(info.promptPassphrase("Passphrase"))
            info.showMessage("Remote notice")
            val repository = checkNotNull(app.remote.client).hostKeyRepository
            val host = if (port == 22) "backup.example.test" else "[backup.example.test]:$port"
            repository.remove("backup.example.test", null)
            repository.remove(host, null)
            assertTrue(info.promptYesNo("Trust this host?"))
            repository.add(HostKey(host, HostKey.SSHRSA, byteArrayOf(1, 2, 3)), null)
            assertFalse(info.promptYesNo("Replace this host key?"))
            assertEquals(port, app.remote.port)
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

    @Implements(JSch::class, isInAndroidSdk = false)
    class JschShadow {
        @RealObject private lateinit var client: JSch

        @Implementation
        fun getSession(username: String, host: String, port: Int): Session {
            val state = state()
            state.client = client
            state.host = host
            state.port = port
            state.username = username
            val session: Session = Shadow.directlyOn(client, JSch::class.java, "getSession",
                ClassParameter.from(String::class.java, username), ClassParameter.from(String::class.java, host),
                ClassParameter.from(Int::class.javaPrimitiveType!!, port))
            state.session = session
            return session
        }
    }

    @Implements(Session::class, isInAndroidSdk = false)
    class SessionShadow {
        @Implementation
        fun setPassword(password: ByteArray) { state().password = password.copyOf() }

        @Implementation
        fun connect(timeout: Int) {
            state().sessionTimeouts.add(timeout)
            if (Failure.SessionConnect in state().failures) throw JSchException("Connection refused")
        }

        @Implementation
        fun openChannel(type: String): Channel {
            state().channelType = type
            if (Failure.OpenChannel in state().failures) throw JSchException("Channel unavailable")
            return ChannelSftp()
        }

        @Implementation
        fun disconnect() { state().sessionDisconnected = true }
    }

    @Implements(Channel::class, isInAndroidSdk = false)
    sealed class ChannelShadow {
        @Implementation
        fun connect(timeout: Int) {
            state().channelTimeouts.add(timeout)
            if (Failure.ChannelConnect in state().failures) throw JSchException("Channel connection refused")
        }

        @Implementation
        open fun disconnect() { state().channelDisconnected = true }
    }

    @Implements(ChannelSftp::class, isInAndroidSdk = false)
    class SftpShadow : ChannelShadow() {
        @Implementation
        fun cd(path: String) {
            state().folder = path
            if (Failure.Directory in state().failures) throw SftpException(ChannelSftp.SSH_FX_FAILURE, "Directory unavailable")
        }

        @Implementation
        fun put(source: InputStream, destination: String) {
            val state = state()
            state.operations.add("put:$destination")
            val bytes = source.readBytes()
            state.files[destination] = if (Failure.Upload in state.failures) bytes.take(12).toByteArray() else bytes
            if (Failure.Upload in state.failures) throw SftpException(ChannelSftp.SSH_FX_FAILURE, "Upload interrupted")
        }

        @Implementation
        fun rename(source: String, destination: String) {
            val state = state()
            state.operations.add("rename:$source:$destination")
            if (Failure.Rename in state.failures) throw SftpException(ChannelSftp.SSH_FX_FAILURE, "Rename refused")
            state.files[destination] = checkNotNull(state.files.remove(source))
        }

        @Implementation
        fun rm(path: String) {
            val state = state()
            state.operations.add("rm:$path")
            if (Failure.Remove in state.failures) throw SftpException(ChannelSftp.SSH_FX_FAILURE, "Removal refused")
            state.files.remove(path)
        }

        @Implementation
        override fun disconnect() { super.disconnect() }
    }

    companion object {
        private fun state() = (RuntimeEnvironment.getApplication() as BackupApplication).remote
    }
}
