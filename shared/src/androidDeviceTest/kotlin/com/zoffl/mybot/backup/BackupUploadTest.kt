package com.zoffl.mybot.backup

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.SftpException
import com.zoffl.mybot.projects.Project
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.settings.BackupConnection
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.CopyOption
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.util.UUID
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.zoffl.mybot.serialization.appJson
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.util.OsUtils
import org.apache.sshd.common.util.io.PathUtils
import org.apache.sshd.common.util.security.SecurityUtils
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.sftp.common.SftpConstants
import org.apache.sshd.sftp.server.SftpEventListener
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

class BackupUploadTest {
    @Test
    fun uploadPublishesCompleteArchivesAndTrustsTheSameServerAgain() = runBlocking {
        SftpFixture().use { fixture ->
            val projects = ProjectsState(listOf(Project("demo", "Demo", "demo", "chat")), "demo")
            val backup = SessionBackup(fixture.application)
            val first = backup.upload(fixture.connection, projects, "default-chat")
            val second = backup.upload(fixture.connection, projects, "default-chat")
            assertNotEquals(first, second)
            assertEquals(setOf(first, second), fixture.uploads.list()!!.toSet())
            for (name in listOf(first, second)) {
                assertTrue("Backups must be downloadable ZIP files", name.endsWith(".zip"))
                ZipFile(File(fixture.uploads, name)).use { zip ->
                    assertEquals("keep", zip.getInputStream(zip.getEntry("workspace/keep.txt")).bufferedReader().use { it.readText() })
                    val metadata = appJson.parseToJsonElement(zip.getInputStream(zip.getEntry("projects.json")).bufferedReader().use { it.readText() }).jsonObject
                    assertEquals("demo", metadata.getValue("selectedId").jsonPrimitive.content)
                    assertEquals("default-chat", metadata.getValue("defaultSessionId").jsonPrimitive.content)
                    assertFalse(zip.entries().asSequence().any { it.name.endsWith("auth.json") })
                }
            }
            fixture.assertLocalCleanup()
        }
    }

    @Test
    fun rejectedCredentialsAndMissingFoldersLeaveNoArchives() = runBlocking {
        SftpFixture().use { fixture ->
            val backup = SessionBackup(fixture.application)
            val authenticationFailure = runCatching {
                backup.upload(fixture.connection.copy(password = "incorrect"), ProjectsState())
            }.exceptionOrNull()
            assertTrue(authenticationFailure.toString(), authenticationFailure is JSchException)
            fixture.assertLocalCleanup()
            val folderFailure = runCatching {
                backup.upload(fixture.connection.copy(folder = "/missing"), ProjectsState())
            }.exceptionOrNull()
            assertTrue(folderFailure.toString(), folderFailure is SftpException)
            assertTrue(fixture.uploads.list()!!.isEmpty())
            fixture.assertLocalCleanup()
        }
    }

    @Test
    fun changedHostKeysAreRejectedWithoutChangingPreviousBackups() = runBlocking {
        SftpFixture().use { fixture ->
            val backup = SessionBackup(fixture.application)
            val name = backup.upload(fixture.connection, ProjectsState())
            val original = File(fixture.uploads, name).readBytes()
            fixture.server.keyPairProvider = hostKey()
            val failure = runCatching { backup.upload(fixture.connection, ProjectsState()) }.exceptionOrNull()
            assertTrue(failure.toString(), failure is JSchException)
            assertEquals(listOf(name), fixture.uploads.list()!!.toList())
            assertArrayEquals(original, File(fixture.uploads, name).readBytes())
            fixture.assertLocalCleanup()
        }
    }

    @Test
    fun rejectedWritesAndRenamesRemoveIncompleteRemoteFiles() = runBlocking {
        for (operation in listOf(RejectedOperation.WRITE, RejectedOperation.RENAME)) {
            SftpFixture(operation).use { fixture ->
                val failure = runCatching {
                    SessionBackup(fixture.application).upload(fixture.connection, ProjectsState())
                }.exceptionOrNull()
                assertTrue("$operation $failure", failure is SftpException)
                assertTrue(operation.toString(), fixture.uploads.list()!!.isEmpty())
                fixture.assertLocalCleanup()
            }
        }
    }

    private enum class RejectedOperation { NONE, WRITE, RENAME }

    private class SftpFixture(rejectedOperation: RejectedOperation = RejectedOperation.NONE) : Closeable {
        private val root = File(
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "backup-sftp-${UUID.randomUUID()}",
        ).apply { mkdirs() }
        private val files = File(root, "files").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }
        private val noBackup = File(root, "no-backup").apply { mkdirs() }
        private val remote = File(root, "remote").apply { mkdirs() }
        val uploads = File(remote, "uploads").apply { mkdirs() }
        val application = object : Application() {
            override fun getFilesDir() = files
            override fun getCacheDir() = cache
            override fun getNoBackupFilesDir() = noBackup
        }
        val server = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = hostKey()
            setPasswordAuthenticator { username, password, _ -> username == "backup" && password == "password" }
            fileSystemFactory = VirtualFileSystemFactory(remote.toPath())
            val sftp = SftpSubsystemFactory.Builder().build()
            sftp.addSftpEventListener(object : SftpEventListener {
                override fun received(session: ServerSession, type: Int, id: Int) {
                    if (rejectedOperation == RejectedOperation.WRITE && type == SftpConstants.SSH_FXP_WRITE) {
                        throw IOException("Remote storage rejected the write")
                    }
                }

                override fun moving(session: ServerSession, srcPath: Path, dstPath: Path, opts: MutableCollection<CopyOption>) {
                    if (rejectedOperation == RejectedOperation.RENAME) throw IOException("Remote storage rejected the rename")
                }
            })
            subsystemFactories = listOf(sftp)
        }
        val connection: BackupConnection

        init {
            File(files, "linux/data/workspace/keep.txt").apply { parentFile!!.mkdirs(); writeText("keep") }
            File(files, "linux/data/sessions/chat/auth.json").apply { parentFile!!.mkdirs(); writeText("secret") }
            try {
                server.start()
                connection = BackupConnection("127.0.0.1", server.port.toString(), "backup", "password", "/uploads")
            } catch (failure: Throwable) {
                server.close(true)
                root.deleteRecursively()
                throw failure
            }
        }

        fun assertLocalCleanup() {
            assertTrue(cache.list()!!.isEmpty())
            assertEquals("keep", File(files, "linux/data/workspace/keep.txt").readText())
            assertEquals("secret", File(files, "linux/data/sessions/chat/auth.json").readText())
        }

        override fun close() {
            try {
                server.stop(true)
            } finally {
                root.deleteRecursively()
            }
        }
    }

    private companion object {
        @BeforeClass
        @JvmStatic
        fun configureAndroidDirectories() {
            SecurityUtils.setAPrioriDisabledProvider(SecurityUtils.BOUNCY_CASTLE, true)
            val directory = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath()
            PathUtils.setUserHomeFolderResolver { directory }
            OsUtils.setCurrentWorkingDirectoryResolver { directory }
        }

        fun hostKey(): KeyPairProvider = KeyPairProvider.wrap(KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair())
    }
}
