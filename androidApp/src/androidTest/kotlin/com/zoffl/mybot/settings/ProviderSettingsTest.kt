package com.zoffl.mybot.settings

import android.util.AtomicFile

import com.zoffl.mybot.result.assertSuccess

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test
import com.zoffl.mybot.gateway.settings.ProviderSettings

class ProviderSettingsTest {
    @Test
    fun startupPreservesCredentialsForEveryProvider() {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "settings-${System.nanoTime()}")
        try {
            directory.mkdirs()
            val auth = File(directory, "auth.json")
            val content = """{"openai":{"type":"api_key","key":"saved-key"},"anthropic":{"type":"oauth","access":"token","refresh":"refresh-token","expires":123}}"""
            auth.writeText(content)
            ProviderSettings(AtomicFile(File(directory, "auth.json"))).initialize().assertSuccess()
            assertEquals(content, auth.readText())
        } finally { directory.deleteRecursively() }
    }
}
