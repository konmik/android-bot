package com.zoffl.mybot

import android.app.Application
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ConversationSession
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.monitor.ProcessMonitor
import com.zoffl.mybot.monitor.RamReading
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderAuthState
import com.zoffl.mybot.settings.ProviderModelsClient
import java.io.File
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderModelsIntegrationTest {
    @Test
    fun nativeModelCatalogStoreSurvivesProcessRestart() = runBlocking {
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        DeviceControl.start(application)
        val directory = File(application.cacheDir, "pi-catalog-store-${UUID.randomUUID()}")
        val isolated = object : Application() {
            init { attachBaseContext(application) }
            override fun getFilesDir() = File(directory, "files").apply { mkdirs() }
            override fun getCacheDir() = File(directory, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(directory, "no-backup").apply { mkdirs() }
        }
        val script = File(isolated.filesDir, "linux/data/workspace/native-store.mjs")
        script.parentFile!!.mkdirs()
        script.writeText("""
            import assert from "node:assert/strict";
            import { FileModelsStore } from "/opt/pi/packages/coding-agent/src/core/models-store.ts";
            const store = new FileModelsStore("/credentials/models-store.json");
            const entry = { models: [{id:"account-model", name:"Account model", provider:"native-test"}], fetchedAt:123 };
            if (process.argv[2] === "write") await store.write("native-test", entry);
            else assert.deepEqual(await store.read("native-test"), entry);
            process.stdout.write("ok");
        """.trimIndent())
        for (operation in listOf("write", "read")) {
            val owner = DeviceControl.register()
            var process: Process? = null
            try {
                val child = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Process> { continuation ->
                    PiRuntimeTestBridge.openShell(isolated, "/usr/local/bin/node --import /opt/pi/packages/coding-agent/src/experimental/source-resolver.ts /workspace/native-store.mjs $operation", owner, continuation)
                }
                process = child
                child.outputStream.bufferedWriter().use { it.write("run\n") }
                assertTrue(child.waitFor(60, java.util.concurrent.TimeUnit.SECONDS))
                val output = child.inputStream.bufferedReader().readText()
                val error = child.errorStream.bufferedReader().readText()
                assertEquals(error, 0, child.exitValue())
                assertEquals("ok", output)
            } finally {
                process?.destroy()
                DeviceControl.unregister(owner)
            }
        }
    }

    @Test
    fun piSearchScopesAndAuthenticationCompletionUseNativeRules() = runBlocking {
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        DeviceControl.start(application)
        val directory = File(application.cacheDir, "pi-selection-${UUID.randomUUID()}")
        val isolated = object : Application() {
            init { attachBaseContext(application) }
            override fun getFilesDir() = File(directory, "files").apply { mkdirs() }
            override fun getCacheDir() = File(directory, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(directory, "no-backup").apply { mkdirs() }
        }
        var context = com.zoffl.mybot.settings.ProviderContext()
        val selections = kotlinx.coroutines.channels.Channel<ModelRef>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val client = ProviderModelsClient(isolated, { context }, { _, model -> selections.send(model) })
        try {
            val initial = withTimeout(120_000) { client.load() }
            val pro = initial.models.first { it.provider == "deepseek" && it.modelId == "deepseek-v4-pro" }.ref
            val fuzzy = client.query(com.zoffl.mybot.settings.ProviderQuery(modelSearch = "dsv4p", scope = "all"))
            assertEquals(pro, fuzzy.models.first().ref)
            assertTrue(client.query(com.zoffl.mybot.settings.ProviderQuery(providerSearch = "ChatGPT", method = "oauth")).providerMatches.contains("openai"))
            val projectSettings = File(isolated.filesDir, "linux/data/projects/native-scope/.pi/settings.json")
            projectSettings.parentFile!!.mkdirs()
            projectSettings.writeText("""{"enabledModels":["deepseek/deepseek-v4-pro"],"defaultProvider":"deepseek","defaultModel":"deepseek-v4-pro"}""")
            client.releaseScreen()
            context = com.zoffl.mybot.settings.ProviderContext(cwd = "/projects/native-scope")
            val scoped = client.load()
            assertTrue(scoped.hasScopes)
            assertEquals("scoped", scoped.scope)
            assertEquals(listOf(pro), scoped.models.map { it.ref })
            assertEquals(pro, scoped.defaultModel)
            val all = client.query(com.zoffl.mybot.settings.ProviderQuery(scope = "all"))
            assertTrue(all.models.size > scoped.models.size)
            client.refresh()
            withTimeout(5_000) {
                assertTrue(client.query(com.zoffl.mybot.settings.ProviderQuery(scope = "all")).models.any { it.ref == pro })
                assertEquals(pro, client.setDefault(pro).defaultModel)
            }
            client.cancelRefresh()
            val reopenedPicker = withTimeout(5_000) {
                client.query(com.zoffl.mybot.settings.ProviderQuery(modelSearch = "dsv4p", scope = "all"))
            }
            assertEquals(pro, reopenedPicker.models.first().ref)
            assertEquals(pro, withTimeout(5_000) { client.setDefault(pro).defaultModel })
            client.releaseScreen()
            context = com.zoffl.mybot.settings.ProviderContext(sessionId = UUID.randomUUID().toString())
            client.load()
            suspend fun authenticate() = coroutineScope {
                val result = async { client.login("deepseek", "api_key") }
                val prompt = withTimeout(30_000) { client.auth.first { it.prompt != null }.prompt!! }
                client.respond(prompt.id, "native-selection-test-key")
                withTimeout(30_000) { result.await() }
            }
            val configured = authenticate()
            assertTrue(selections.tryReceive().isFailure)
            assertTrue(requireNotNull(configured.providers.first { it.id == "deepseek" }.status).contains("API key"))
            context = context.copy(model = pro)
            authenticate()
            assertTrue(selections.tryReceive().isFailure)
        } finally {
            client.close()
            selections.close()
        }
    }

    @Test
    fun chatGptLoginUsesPiInstallationIdAcrossCancelledAttempts() = runBlocking {
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        DeviceControl.start(application)
        val directory = File(application.cacheDir, "chatgpt-login-${UUID.randomUUID()}")
        val isolated = object : Application() {
            init { attachBaseContext(application) }
            override fun getFilesDir() = File(directory, "files").apply { mkdirs() }
            override fun getCacheDir() = File(directory, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(directory, "no-backup").apply { mkdirs() }
        }
        val client = ProviderModelsClient(isolated)
        var previousDeviceId: String? = null
        try {
            withTimeout(120_000) { client.load() }
            repeat(2) {
                val hostId = coroutineScope {
                    val login = async { runCatching { client.login("openai", "oauth") } }
                    val authorization = async {
                        client.auth.first { it.url != null && it.prompt?.type == "manual_code" }
                    }
                    try {
                        val auth = withTimeout(60_000) {
                            select<ProviderAuthState> {
                                authorization.onAwait { it }
                                login.onAwait { throw AssertionError("ChatGPT login did not reach authorization.", it.exceptionOrNull()) }
                            }
                        }
                        assertEquals("auth_url", auth.eventType)
                        assertTrue(auth.running)
                        val uri = Uri.parse(checkNotNull(auth.url))
                        assertEquals("auth.openai.com", uri.host)
                        uri.getQueryParameter("ext_agent_host_id")
                    } finally {
                        authorization.cancel()
                        client.cancelAuth()
                        val result = withTimeout(30_000) { login.await() }
                        assertTrue(result.exceptionOrNull() is CancellationException)
                    }
                }
                val settings = org.json.JSONObject(File(isolated.filesDir, "pi/agent/settings.json").readText())
                val deviceId = settings.getString("deviceId")
                assertEquals(deviceId, UUID.fromString(deviceId).toString())
                assertEquals("urn:uuid:$deviceId", hostId)
                previousDeviceId?.let { assertEquals(it, deviceId) }
                previousDeviceId = deviceId
                client.releaseScreen()
            }
        } finally {
            client.cancelAuth()
            client.close()
        }
    }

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
        var newChat: ConversationSession? = null
        try {
            val initial = withTimeout(120_000) { client.load() }
            assertTrue(initial.providers.any { it.id == "openai" })
            assertTrue(initial.providers.any { it.id == "anthropic" })
            assertFalse(initial.models.any { it.provider == "openai" })
            assertNull(initial.defaultModel)
            val monitor = ProcessMonitor()
            suspend fun awaitStopped() = withTimeout(15_000) {
                while (monitor.load().pi != RamReading.Stopped) delay(50)
            }
            client.releaseScreen()
            awaitStopped()

            suspend fun authenticate(provider: String): ProviderCatalog = coroutineScope {
                val result = async { client.login(provider, "api_key") }
                val prompt = withTimeout(30_000) { client.auth.first { it.prompt != null }.prompt!! }
                assertEquals("secret", prompt.type)
                client.respond(prompt.id, "test-$provider-provider-key")
                withTimeout(30_000) { result.await() }
            }

            authenticate("openai")
            val configured = authenticate("anthropic")
            assertTrue(configured.providers.filter { it.id in setOf("openai", "anthropic") }.all { it.configured })
            val openai = configured.models.first { it.provider == "openai" }.ref
            val anthropic = configured.models.first { it.provider == "anthropic" }.ref
            assertEquals(openai, client.setDefault(openai).defaultModel)

            val sessionId = UUID.randomUUID().toString()
            val first = ConversationSession(isolated, sessionId = sessionId)
            chat = first
            val opened = withTimeout(120_000) { first.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed } }
            assertEquals(opened.error, ChatPhase.Ready, opened.phase)
            assertEquals(openai, opened.model)
            first.selectModel(anthropic)
            withTimeout(30_000) { first.state.first { it.model == anthropic } }
            assertEquals(openai, client.load().defaultModel)
            first.selectModel(anthropic, persist = true)
            assertEquals(anthropic, client.load().defaultModel)
            first.close()

            val reopened = ConversationSession(isolated, sessionId = sessionId)
            chat = reopened
            val restored = withTimeout(120_000) { reopened.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed } }
            assertEquals(restored.error, ChatPhase.Ready, restored.phase)
            assertEquals(anthropic, restored.model)
            client.setDefault(openai)
            assertEquals(anthropic, reopened.state.value.model)
            val fresh = ConversationSession(isolated, sessionId = UUID.randomUUID().toString())
            newChat = fresh
            val freshState = withTimeout(120_000) { fresh.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed } }
            assertEquals(freshState.error, ChatPhase.Ready, freshState.phase)
            assertEquals(openai, freshState.model)
            fresh.close()
            newChat = null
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
            val piSettings = org.json.JSONObject(File(isolated.filesDir, "pi/agent/settings.json").readText())
            assertEquals(openai.provider, piSettings.getString("defaultProvider"))
            assertEquals(openai.modelId, piSettings.getString("defaultModel"))
            assertFalse(File(isolated.filesDir, "pi/agent/default-model.json").exists())
            reopened.close()
            chat = null
            client.releaseScreen()
            awaitStopped()
        } finally {
            chat?.close()
            newChat?.close()
            client.close()
        }
    }
}
