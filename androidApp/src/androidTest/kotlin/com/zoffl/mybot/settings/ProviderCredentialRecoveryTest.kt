package com.zoffl.mybot.settings

import android.util.AtomicFile

import com.zoffl.mybot.result.assertSuccess
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.zoffl.mybot.gateway.settings.ProviderSettings

class ProviderCredentialRecoveryTest {
    @get:Rule
    val temporary = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    @Test
    fun firstStartupCreatesAReadableCredentialFileWithoutInventingAnApiKey() {
        val directory = temporary.root

        ProviderSettings(AtomicFile(File(directory, "auth.json"))).initialize().assertSuccess()

        assertEquals(0, JSONObject(File(directory, "auth.json").readText()).length())
    }

    @Test
    fun startupRestoresBackupCredentialsBeforeTheAgentReadsThem() {
        verifyBackupRecovery(partialBase = false)
    }

    @Test
    fun startupReplacesAnInterruptedCredentialFileWithItsCompleteBackup() {
        verifyBackupRecovery(partialBase = true)
    }

    private fun verifyBackupRecovery(partialBase: Boolean) {
        val directory = temporary.root
        val auth = File(directory, "auth.json")
        val backup = File(directory, "auth.json.bak")
        val saved = """{"deepseek":{"type":"api_key","key":"recovered-key"},"other":{"type":"api_key","key":"other-key"}}"""
        backup.writeText(saved)
        if (partialBase) auth.writeText("{\"deepseek\":")

        ProviderSettings(AtomicFile(File(directory, "auth.json"))).initialize().assertSuccess()

        assertTrue("Credentials must be available without opening settings", auth.isFile)
        assertEquals(saved, auth.readText())
        assertFalse(backup.exists())
        ProviderSettings(AtomicFile(File(directory, "auth.json"))).initialize().assertSuccess()
        assertEquals(saved, auth.readText())
    }
}
