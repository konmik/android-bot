package com.zoffl.mybot

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.zoffl.mybot.settings.BackupProtocol
import com.zoffl.mybot.settings.BackupSettings
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class BackupDownloadTest {
    @Test
    fun uploadedBackupContainsTheLinuxConversation() = runBlocking {
        val filename = InstrumentationRegistry.getArguments().getString("backupName").orEmpty()
        assumeTrue(filename.matches(Regex("backup-[A-Za-z0-9-]+\\.zip")))
        val expectedText = checkNotNull(InstrumentationRegistry.getArguments().getString("backupText"))
        require(expectedText.isNotBlank())
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val settings = BackupSettings(app.noBackupFilesDir).load()
        assertEquals(BackupProtocol.SFTP, settings.protocol)
        val jsch = JSch().apply { setKnownHosts(File(app.noBackupFilesDir, "backup-known-hosts").path) }
        val connection = jsch.getSession(settings.username, settings.host, settings.port.toInt()).apply {
            setPassword(settings.password)
            setConfig("StrictHostKeyChecking", "yes")
            setConfig("PreferredAuthentications", "password,keyboard-interactive")
            timeout = 30_000
        }
        val folder = File(app.cacheDir, "backup-verification").apply { mkdirs() }
        val archive = File(folder, filename)
        try {
            connection.connect(30_000)
            val channel = connection.openChannel("sftp") as ChannelSftp
            try {
                channel.connect(30_000)
                channel.cd(settings.folder)
                archive.outputStream().use { channel.get(filename, it) }
            } finally {
                channel.disconnect()
            }
        } finally {
            connection.disconnect()
        }
        ZipFile(archive).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toList()
            assertFalse(names.any { "auth.json" in it || it.endsWith("-wal") || it.endsWith("-shm") })
            assertTrue(names.any { it.startsWith("workspace/") })
            val metadata = JSONObject(zip.getInputStream(zip.getEntry("projects.json")).bufferedReader().use { it.readText() })
            assertEquals("embedded-linux", metadata.getString("runtime"))
            val databaseEntry = names.single { it.endsWith("/session.sqlite") }
            val restored = File(folder, "restored.sqlite")
            try {
                zip.getInputStream(zip.getEntry(databaseEntry)).use { input -> restored.outputStream().use { input.copyTo(it) } }
                SQLiteDatabase.openDatabase(restored.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
                    db.rawQuery("PRAGMA integrity_check", null).use { assertTrue(it.moveToFirst()); assertEquals("ok", it.getString(0)) }
                }
                assertTrue(restored.readBytes().toString(Charsets.UTF_8).contains(expectedText))
            } finally {
                restored.delete()
            }
        }
    }
}
