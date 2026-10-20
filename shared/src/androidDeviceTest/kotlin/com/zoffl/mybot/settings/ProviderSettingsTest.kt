package com.zoffl.mybot.settings

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderSettingsTest {
    @Test
    fun savesAcrossOwnersAndPreservesOtherProviders() = runBlocking {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "settings-${System.nanoTime()}")
        try {
            directory.mkdirs()
            File(directory, "auth.json").writeText("""{"other":{"type":"api_key","key":"other-key"}}""")
            val settings = ProviderSettings(directory)
            assertEquals("", settings.loadKey())
            settings.saveKey("  saved-key  ")
            assertEquals("saved-key", ProviderSettings(directory).loadKey())
            val auth = JSONObject(File(directory, "auth.json").readText())
            assertEquals("other-key", auth.getJSONObject("other").getString("key"))
            settings.initialize()
            assertEquals("saved-key", settings.loadKey())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun invalidKeysNeverCreateCredentialsAndMalformedFilesArePreserved() = runBlocking {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "settings-${System.nanoTime()}")
        try {
            val settings = ProviderSettings(directory)
            assertEquals("", settings.loadKey())
            for (key in listOf("", "has space", "!command", "\$ENV", "key\$ENV", "has\nline", "has\u0000control")) {
                assertTrue(runCatching { settings.saveKey(key) }.isFailure)
            }
            assertFalse(File(directory, "auth.json").exists())
            directory.mkdirs()
            File(directory, "auth.json").writeText("malformed")
            assertTrue(runCatching { settings.saveKey("valid-key") }.isFailure)
            assertEquals("malformed", File(directory, "auth.json").readText())
        } finally {
            directory.deleteRecursively()
        }
    }
}
