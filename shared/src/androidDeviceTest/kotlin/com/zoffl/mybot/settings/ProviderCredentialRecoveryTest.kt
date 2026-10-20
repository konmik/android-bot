package com.zoffl.mybot.settings

import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProviderCredentialRecoveryTest {
    @get:Rule
    val temporary = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    @Test
    fun firstStartupCreatesAReadableCredentialFileWithoutInventingAnApiKey() = runBlocking {
        val directory = temporary.root

        ProviderSettings(directory).initialize()

        assertEquals(0, JSONObject(File(directory, "auth.json").readText()).length())
        assertEquals("", ProviderSettings(directory).loadKey())
    }

    @Test
    fun unsupportedOrInvalidSavedCredentialsAreReportedWithoutDestroyingThem() = runBlocking {
        val file = File(temporary.root, "auth.json")
        for (content in listOf(
            """{"deepseek":{"type":"oauth","key":"valid-key"}}""",
            """{"deepseek":{"type":"api_key","key":"invalid key"}}""",
        )) {
            file.writeText(content)

            assertThrows(IllegalArgumentException::class.java) { runBlocking { ProviderSettings(temporary.root).loadKey() } }

            assertEquals(content, file.readText())
        }
    }

    @Test
    fun startupRestoresBackupCredentialsBeforeTheAgentReadsThem() {
        verifyBackupRecovery(partialBase = false)
    }

    @Test
    fun startupReplacesAnInterruptedCredentialFileWithItsCompleteBackup() {
        verifyBackupRecovery(partialBase = true)
    }

    @Test
    fun failingToStartASavePreservesTheOldKeyAndAllowsRetry() = runBlocking {
        val directory = temporary.root
        val settings = ProviderSettings(directory)
        settings.saveKey("original-key")
        try {
            Os.chmod(directory.path, 365)

            assertThrows(IOException::class.java) { runBlocking { settings.saveKey("replacement-key") } }

            assertEquals("original-key", ProviderSettings(directory).loadKey())
        } finally {
            Os.chmod(directory.path, 493)
        }
        settings.saveKey("replacement-key")
        assertEquals("replacement-key", ProviderSettings(directory).loadKey())
    }

    @Test
    fun interruptedSavesKeepTheCommittedKeyAndRemovePartialCredentials() = runBlocking {
        val directory = temporary.root
        val settings = ProviderSettings(directory)
        settings.saveKey("original-key")
        val auth = File(directory, "auth.json")
        val committed = auth.readText()
        val storage = FailingSettingsWrite(auth)

        assertThrows(IOException::class.java) { runBlocking { ProviderSettings(storage).saveKey("replacement-key") } }

        assertTrue("The failure must happen after writing starts", storage.wrotePartialData)
        assertEquals(committed, auth.readText())
        assertFalse(Files.exists(File(directory, "auth.json.new").toPath(), LinkOption.NOFOLLOW_LINKS))
        settings.saveKey("replacement-key")
        assertEquals("replacement-key", ProviderSettings(directory).loadKey())
    }

    private fun verifyBackupRecovery(partialBase: Boolean) {
        val directory = temporary.root
        val auth = File(directory, "auth.json")
        val backup = File(directory, "auth.json.bak")
        val saved = """{"deepseek":{"type":"api_key","key":"recovered-key"},"other":{"type":"api_key","key":"other-key"}}"""
        backup.writeText(saved)
        if (partialBase) auth.writeText("{\"deepseek\":")

        ProviderSettings(directory).initialize()

        assertTrue("Credentials must be available without opening settings", auth.isFile)
        assertEquals(saved, auth.readText())
        assertFalse(backup.exists())
        ProviderSettings(directory).initialize()
        assertEquals(saved, auth.readText())
    }
}
