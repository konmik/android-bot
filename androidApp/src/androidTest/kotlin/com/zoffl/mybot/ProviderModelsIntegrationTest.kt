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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderModelsIntegrationTest {
    @Test
    fun defaultBootstrapPreservesNativeSettings() = withIsolatedApplication("pi-default-bootstrap") { isolated ->
        val script = File(isolated.filesDir, "linux/data/workspace/default-bootstrap.mjs")
        script.parentFile!!.mkdirs()
        script.writeText("""
            import assert from "node:assert/strict";
            import { mkdir, readFile, writeFile } from "node:fs/promises";
            import { initializeDefaultModel, createModelRuntime } from "/opt/mybot/models.mjs";
            import { SettingsManager } from "/opt/pi/packages/coding-agent/src/core/settings-manager.ts";
            import { findInitialAgentModel } from "/opt/pi/packages/coding-agent/src/experimental/durable/harness-setup.ts";
            const path = "/credentials/settings.json";
            const read = async () => JSON.parse(await readFile(path, "utf8"));
            const write = value => writeFile(path, JSON.stringify(value));
            await write({});
            const runtime = await createModelRuntime();
            const { model } = await findInitialAgentModel(SettingsManager.create("/workspace", "/credentials", {projectTrusted:false}), runtime);
            assert.ok(model);
            assert.equal(model.provider, "deepseek");
            assert.equal(model.modelId, "deepseek-flash");
            assert.ok(runtime.getModel(model.provider, model.modelId).input.includes("image"));
            assert.ok(runtime.getAvailableSnapshot().every(candidate => candidate.input.includes("image")));
            assert.throws(() => runtime.getModel("deepseek", "deepseek-v4-pro"), /supporting images/);
            const expected = {defaultProvider:model.provider, defaultModel:model.modelId};
            await initializeDefaultModel();
            assert.deepEqual(await read(), expected);
            await initializeDefaultModel();
            assert.deepEqual(await read(), expected);
            const unsupported = {defaultProvider:"deepseek", defaultModel:"deepseek-v4-pro", theme:"light"};
            await write(unsupported);
            await initializeDefaultModel();
            await assert.rejects(findInitialAgentModel(SettingsManager.create("/workspace", "/credentials", {projectTrusted:false}), runtime), /supporting images/);
            assert.deepEqual(await read(), unsupported);
            await writeFile("/credentials/auth.json", JSON.stringify({openai:{type:"api_key",key:"image-bootstrap-test-key"}}));
            await runtime.refresh({allowNetwork:false});
            const other = runtime.getAvailableSnapshot().find(candidate => candidate.provider !== model.provider || candidate.id !== model.modelId);
            assert.ok(other);
            const explicit = {defaultProvider:other.provider, defaultModel:other.id, theme:"light"};
            for (const saved of [explicit, {defaultProvider:other.provider}, {defaultModel:other.id}]) {
                await write(saved);
                await initializeDefaultModel();
                assert.deepEqual(await read(), saved);
            }
            await writeFile("/credentials/auth.json", "{}");
            await mkdir("/workspace/.pi", {recursive:true});
            const project = {defaultProvider:other.provider, defaultModel:other.id};
            await writeFile("/workspace/.pi/settings.json", JSON.stringify(project));
            await write({});
            await initializeDefaultModel();
            assert.deepEqual(await read(), expected);
            assert.deepEqual(JSON.parse(await readFile("/workspace/.pi/settings.json", "utf8")), project);
            await writeFile(path, "{");
            await assert.rejects(initializeDefaultModel(), /Could not save Pi model settings/);
            assert.equal(await readFile(path, "utf8"), "{");
            await write({});
            delete process.env.DEEPSEEK_API_KEY;
            await writeFile("/credentials/auth.json", "{}");
            await initializeDefaultModel();
            assert.deepEqual(await read(), {});
            process.stdout.write("Native default initialization, preservation, project isolation, error, and no-model checks passed.");
        """.trimIndent())
        val owner = DeviceControl.register()
        var process: Process? = null
        try {
            val child = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Process> { continuation ->
                PiRuntimeTestBridge.openShell(isolated, "/usr/local/bin/node --import /opt/pi/packages/coding-agent/src/experimental/source-resolver.ts /workspace/default-bootstrap.mjs", owner, continuation)
            }
            process = child
            child.outputStream.bufferedWriter().use { it.write("run\n") }
            assertTrue(child.waitFor(60, java.util.concurrent.TimeUnit.SECONDS))
            val output = child.inputStream.bufferedReader().readText()
            val error = child.errorStream.bufferedReader().readText()
            assertEquals(error, 0, child.exitValue())
            assertEquals("Native default initialization, preservation, project isolation, error, and no-model checks passed.", output)
        } finally {
            process?.let { PiRuntimeTestBridge.stopProcess(it) }
            DeviceControl.unregister(owner)
        }
    }

    @Test
    fun nativeModelCatalogStoreAndActivityUsePiSource() = withIsolatedApplication("pi-catalog-store") { isolated ->
        val script = File(isolated.filesDir, "linux/data/workspace/native-store.mjs")
        script.parentFile!!.mkdirs()
        script.writeText("""
            import assert from "node:assert/strict";
            import { FileModelsStore } from "/opt/pi/packages/coding-agent/src/core/models-store.ts";
            import { projectWorkingStatus } from "/opt/pi/packages/coding-agent/src/experimental/durable/status.ts";
            assert.deepEqual(projectWorkingStatus({}), {activity:"idle", message:""});
            assert.deepEqual(projectWorkingStatus({generation:{deferred:{}}}), {activity:"working", message:"Waiting for deferred response..."});
            assert.deepEqual(projectWorkingStatus({tools:[{status:"running",name:"bash"}]}), {activity:"working", message:"Running bash... (esc to abort)"});
            assert.deepEqual(projectWorkingStatus({compactions:[{reason:"overflow",attempt:2,retry:{at:5}}]}), {activity:"retrying", message:"Retrying overflow compaction (attempt 3)..."});
            assert.deepEqual(projectWorkingStatus({generation:{attempt:1,retry:{error:"native error"}},compactions:[{reason:"overflow",attempt:2,retry:{at:5}}]}), {activity:"retrying", message:"Retrying (attempt 2): native error"});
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
                process?.let { PiRuntimeTestBridge.stopProcess(it) }
                DeviceControl.unregister(owner)
            }
        }
    }

    @Test
    fun piSearchScopesAndAuthenticationCompletionUseNativeRules() = withIsolatedApplication("pi-selection") { isolated ->
        File(isolated.filesDir, "pi/agent/auth.json").apply {
            parentFile!!.mkdirs()
            writeText("""{"openai":{"type":"api_key","key":"image-selection-test-key"}}""")
        }
        var context = com.zoffl.mybot.settings.ProviderContext()
        val client = ProviderModelsClient(isolated, context = { context })
        try {
            val initial = withTimeout(120_000) { client.load() }
            val image = initial.models.first { it.provider == "openai" && it.modelId == "gpt-4o" }.ref
            assertFalse(initial.models.any { it.modelId == "deepseek-v4-pro" })
            try {
                client.setDefault(ModelRef("deepseek", "deepseek-v4-pro"))
                throw AssertionError("A text-only model was accepted")
            } catch (expected: IllegalStateException) {
                assertTrue(expected.message.orEmpty().contains("supporting images"))
            }
            val fuzzy = client.query(com.zoffl.mybot.settings.ProviderQuery(modelSearch = "gpt4o", scope = "all"))
            assertEquals(image, fuzzy.models.first().ref)
            assertTrue(client.query(com.zoffl.mybot.settings.ProviderQuery(providerSearch = "ChatGPT", method = "oauth")).providerMatches.contains("openai"))
            val flash = initial.models.first { it.provider == "deepseek" && it.modelId == "deepseek-flash" }.ref
            client.releaseScreen()
            val globalSettings = File(isolated.filesDir, "pi/agent/settings.json")
            val global = org.json.JSONObject()
            global.put("enabledModels", org.json.JSONArray(listOf("${image.provider}/${image.modelId}")))
            global.put("defaultProvider", image.provider)
            global.put("defaultModel", image.modelId)
            globalSettings.writeText(global.toString())
            client.load()
            val reloaded = withTimeout(30_000) { client.catalog.first { it?.defaultModel == image && it.hasScopes }!! }
            assertEquals(listOf(image), reloaded.models.map { it.ref })
            client.query(com.zoffl.mybot.settings.ProviderQuery(scope = "all"))
            val selection = ConversationSession(isolated, sessionId = UUID.randomUUID().toString())
            try {
                val opened = withTimeout(120_000) { selection.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed } }
                assertEquals(opened.error, ChatPhase.Ready, opened.phase)
                assertEquals(image, opened.model)
                try {
                    selection.selectModel(ModelRef("deepseek", "deepseek-v4-pro"))
                    throw AssertionError("A text-only conversation model was accepted")
                } catch (expected: IllegalStateException) {
                    assertTrue(expected.message.orEmpty().contains("supporting images"))
                }
                assertEquals(image, selection.state.value.model)
                selection.selectModel(flash, persist = true)
                assertEquals(flash, selection.state.value.model)
                client.load()
                assertEquals(flash, withTimeout(30_000) { client.catalog.first { it?.defaultModel == flash }!! }.defaultModel)
                selection.selectModel(flash, persist = true)
                assertEquals(flash, selection.state.value.model)
            } finally {
                selection.close()
            }
            client.releaseScreen()
            val expanded = client.load()
            assertEquals(flash, expanded.defaultModel)
            assertEquals(setOf(image, flash), expanded.models.map { it.ref }.toSet())
            val enabled = org.json.JSONObject(globalSettings.readText()).getJSONArray("enabledModels")
            assertEquals(listOf("${image.provider}/${image.modelId}", "${flash.provider}/${flash.modelId}"), List(enabled.length()) { enabled.getString(it) })
            val projectSettings = File(isolated.filesDir, "linux/data/projects/native-scope/.pi/settings.json")
            projectSettings.parentFile!!.mkdirs()
            projectSettings.writeText("""{"enabledModels":["openai/gpt-4o"],"defaultProvider":"openai","defaultModel":"gpt-4o"}""")
            client.releaseScreen()
            context = com.zoffl.mybot.settings.ProviderContext(cwd = "/projects/native-scope")
            val scoped = client.load()
            assertTrue(scoped.hasScopes)
            assertEquals("scoped", scoped.scope)
            assertEquals(listOf(image), scoped.models.map { it.ref })
            assertEquals(image, scoped.defaultModel)
            val all = client.query(com.zoffl.mybot.settings.ProviderQuery(scope = "all"))
            assertTrue(all.models.size > scoped.models.size)
            client.refresh()
            withTimeout(5_000) {
                assertTrue(client.query(com.zoffl.mybot.settings.ProviderQuery(scope = "all")).models.any { it.ref == image })
                assertEquals(image, client.setDefault(image).defaultModel)
            }
            client.cancelRefresh()
            val reopenedPicker = withTimeout(5_000) {
                client.query(com.zoffl.mybot.settings.ProviderQuery(modelSearch = "gpt4o", scope = "all"))
            }
            assertEquals(image, reopenedPicker.models.first().ref)
            assertEquals(image, withTimeout(5_000) { client.setDefault(image).defaultModel })
            client.releaseScreen()
            context = com.zoffl.mybot.settings.ProviderContext(sessionId = UUID.randomUUID().toString())
            val workspace = client.load()
            assertTrue(workspace.models.any { it.ref == flash })
            assertEquals(flash, client.setDefault(flash).defaultModel)
            suspend fun authenticate() = coroutineScope {
                val result = async { client.login("deepseek", "api_key") }
                val prompt = withTimeout(30_000) { client.auth.first { it.prompt != null }.prompt!! }
                client.respond(prompt.id, "native-selection-test-key")
                withTimeout(30_000) { result.await() }
            }
            val configured = authenticate()
            assertEquals(flash, client.load().defaultModel)
            assertTrue(requireNotNull(configured.providers.first { it.id == "deepseek" }.status).contains("API key"))
            context = context.copy(model = image)
            authenticate()
            assertEquals(flash, client.load().defaultModel)
        } finally {
            client.close()
        }
    }

    @Test
    fun radiusBrowserChoicePreservesNativeSignInInstructions() = withIsolatedApplication("radius-login") { isolated ->
        val client = ProviderModelsClient(isolated)
        try {
            withTimeout(120_000) { client.load() }
            coroutineScope {
                val login = async { runCatching { client.login("radius", "oauth") } }
                val choice = async { client.auth.first { it.prompt?.type == "select" } }
                var authorized = false
                try {
                    val selection = withTimeout(30_000) {
                        select<ProviderAuthState> {
                            choice.onAwait { it }
                            login.onAwait { throw AssertionError("Radius login did not offer a sign-in method.", it.exceptionOrNull()) }
                        }
                    }
                    val prompt = checkNotNull(selection.prompt)
                    assertTrue(prompt.options.any { it.id == "browser" })
                    client.respond(prompt.id, "browser")
                    val authorization = async { client.auth.first { it.eventType == "auth_url" && it.url != null } }
                    try {
                        val auth = withTimeout(60_000) {
                            select<ProviderAuthState> {
                                authorization.onAwait { it }
                                login.onAwait { throw AssertionError("Radius login did not reach browser authorization.", it.exceptionOrNull()) }
                            }
                        }
                        assertTrue(auth.running)
                        assertEquals("Continue in your browser.", auth.message)
                        authorized = true
                    } finally {
                        authorization.cancel()
                    }
                } finally {
                    choice.cancel()
                    client.cancelAuth()
                    val result = withTimeout(30_000) { login.await() }
                    if (authorized) assertTrue(result.exceptionOrNull() is CancellationException)
                }
            }
        } finally {
            client.cancelAuth()
            client.close()
        }
    }

    @Test
    fun chatGptLoginUsesPiInstallationIdAcrossCancelledAttempts() = withIsolatedApplication("chatgpt-login") { isolated ->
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
    fun providersDefaultsAndChatModelsSurviveReopening() = withIsolatedApplication("provider-models") { isolated ->
        var client = ProviderModelsClient(isolated)
        val conversations = mutableListOf<Pair<ConversationSession, String>>()
        fun conversation(id: String = UUID.randomUUID().toString()) = ConversationSession(isolated, sessionId = id).also { conversations += it to id }
        try {
            val initial = withTimeout(120_000) { client.load() }
            assertTrue(initial.providers.any { it.id == "openai" })
            assertTrue(initial.providers.any { it.id == "anthropic" })
            assertFalse(initial.models.any { it.provider == "openai" })
            assertTrue(initial.models.any { it.ref == initial.defaultModel })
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
            val first = conversation(sessionId)
            val opened = withTimeout(120_000) { first.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed } }
            assertEquals(opened.error, ChatPhase.Ready, opened.phase)
            assertEquals(openai, opened.model)
            first.selectModel(anthropic)
            withTimeout(30_000) { first.state.first { it.model == anthropic } }
            assertEquals(openai, client.load().defaultModel)
            first.selectModel(anthropic, persist = true)
            assertEquals(anthropic, client.load().defaultModel)
            first.close()

            val reopened = conversation(sessionId)
            val restored = withTimeout(120_000) { reopened.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed } }
            assertEquals(restored.error, ChatPhase.Ready, restored.phase)
            assertEquals(anthropic, restored.model)
            client.setDefault(openai)
            assertEquals(anthropic, reopened.state.value.model)
            val fresh = conversation()
            val freshState = withTimeout(120_000) { fresh.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed } }
            assertEquals(freshState.error, ChatPhase.Ready, freshState.phase)
            assertEquals(openai, freshState.model)
            fresh.close()
            try {
                reopened.selectModel(ModelRef("missing-provider", "missing-model"))
                throw AssertionError("An unavailable model was accepted")
            } catch (expected: IllegalStateException) {
                assertFalse(expected.message.orEmpty().contains("test-openai-provider-key"))
            }
            assertEquals(anthropic, reopened.state.value.model)
            reopened.selectModel(anthropic)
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
            client.releaseScreen()
            awaitStopped()
        } finally {
            conversations.forEach { it.first.close() }
            client.close()
            withContext(NonCancellable) {
                for ((session, id) in conversations) kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                    PiRuntimeTestBridge.awaitClosed(session, id, continuation)
                }
            }
        }
    }

    private fun withIsolatedApplication(prefix: String, block: suspend (Application) -> Unit) = runBlocking {
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        DeviceControl.start(application)
        val directory = File(application.cacheDir, "$prefix-${UUID.randomUUID()}")
        val isolated = object : Application() {
            init { attachBaseContext(application) }
            override fun getFilesDir() = File(directory, "files").apply { mkdirs() }
            override fun getCacheDir() = File(directory, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(directory, "no-backup").apply { mkdirs() }
        }
        var failure: Throwable? = null
        try {
            block(isolated)
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try {
                withContext(NonCancellable) {
                    awaitStopped()
                    check(directory.deleteRecursively()) { "Could not remove the test runtime." }
                }
            } catch (error: Throwable) {
                if (failure == null) throw error else failure.addSuppressed(error)
            }
        }
    }

    private suspend fun awaitStopped() = withTimeout(15_000) {
        val monitor = ProcessMonitor()
        while (true) {
            val state = monitor.load()
            if (state.pi == RamReading.Stopped && state.other == RamReading.Stopped) break
            delay(50)
        }
    }
}
