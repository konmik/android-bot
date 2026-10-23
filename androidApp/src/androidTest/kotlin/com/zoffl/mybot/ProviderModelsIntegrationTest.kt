package com.zoffl.mybot

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ConversationSession
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.monitor.ProcessMonitor
import com.zoffl.mybot.monitor.RamReading
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderModelsClient
import java.io.File
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderModelsIntegrationTest {
    @Test
    fun providersDefaultsAndChatModelsSurviveReopening() = runBlocking {
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        DeviceControl.start(application)
        val directory = File(application.cacheDir, "provider-models-${UUID.randomUUID()}")
        val isolated = object : Application() {
            init { attachBaseContext(application) }
            override fun getFilesDir() = File(directory, "files").apply { mkdirs() }
            override fun getCacheDir() = File(directory, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(directory, "no-backup").apply { mkdirs() }
        }
        var client = ProviderModelsClient(isolated)
        var chat: ConversationSession? = null
        try {
            val initial = withTimeout(120_000) { client.load() }
            assertTrue(initial.providers.any { it.id == "openai" })
            assertTrue(initial.providers.any { it.id == "anthropic" })
            assertFalse(initial.models.any { it.provider == "openai" })
            assertTrue(initial.models.any { it.ref == initial.defaultModel })
            val monitor = ProcessMonitor()
            suspend fun awaitStopped() = withTimeout(15_000) {
                while (monitor.load().pi != RamReading.Stopped) delay(50)
            }
            awaitStopped()

            suspend fun authenticate(provider: String): ProviderCatalog = coroutineScope {
                val result = async { client.login(provider, "api_key") }
                val prompt = withTimeout(30_000) { client.auth.first { it.prompt != null }.prompt!! }
                assertEquals("secret", prompt.type)
                client.respond(prompt.id, "test-$provider-provider-key")
                withTimeout(30_000) { result.await() }
            }

            authenticate("openai")
            val authenticated = authenticate("anthropic")
            assertTrue(authenticated.providers.filter { it.id in setOf("openai", "anthropic") }.all { it.authenticated })
            val openai = authenticated.models.first { it.provider == "openai" }.ref
            val anthropic = authenticated.models.first { it.provider == "anthropic" }.ref
            assertEquals(openai, client.setDefault(openai).defaultModel)

            val sessionId = UUID.randomUUID().toString()
            val first = ConversationSession(isolated, sessionId = sessionId)
            chat = first
            val opened = withTimeout(120_000) { first.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed } }
            assertEquals(opened.error, ChatPhase.Ready, opened.phase)
            assertEquals(openai, opened.model)
            first.selectModel(anthropic)
            withTimeout(30_000) { first.state.first { it.model == anthropic } }
            client.setDefault(openai)
            first.close()

            val reopened = ConversationSession(isolated, sessionId = sessionId)
            chat = reopened
            val restored = withTimeout(120_000) { reopened.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed } }
            assertEquals(restored.error, ChatPhase.Ready, restored.phase)
            assertEquals(anthropic, restored.model)
            try {
                reopened.selectModel(ModelRef("missing-provider", "missing-model"))
                throw AssertionError("An unavailable model was accepted")
            } catch (expected: IllegalStateException) {
                assertFalse(expected.message.orEmpty().contains("test-openai-provider-key"))
            }
            assertEquals(anthropic, reopened.state.value.model)

            client.close()
            client = ProviderModelsClient(isolated)
            val saved = withTimeout(60_000) { client.load() }
            assertEquals(openai, saved.defaultModel)
            assertTrue(saved.models.any { it.ref == openai })
            assertTrue(saved.models.any { it.ref == anthropic })
            reopened.close()
            chat = null
            awaitStopped()
        } finally {
            chat?.close()
            client.close()
        }
    }
}
