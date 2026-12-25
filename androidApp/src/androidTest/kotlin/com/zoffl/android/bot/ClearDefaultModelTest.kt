package com.zoffl.android.bot

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.pressBack
import androidx.test.filters.LargeTest
import android.app.Application
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.runtime.AgentInstaller
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.gateway.runtime.AndroidProcessGroups
import com.zoffl.android.bot.gateway.runtime.DecodedWireEvent
import com.zoffl.android.bot.gateway.runtime.HOST_MOUNT_DIRECTORY
import com.zoffl.android.bot.gateway.runtime.LinuxProcessId
import com.zoffl.android.bot.gateway.runtime.PiSessionEvent
import com.zoffl.android.bot.gateway.runtime.decodeSessionEvent
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.runtime.nodeCommand
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.receive
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.projects.OPEN_CHAT_CWD
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.koin.core.context.GlobalContext

@LargeTest
class ClearDefaultModelTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun clearShowsTheModelSelectedInSettings() {
        val dependencies = GlobalContext.get()
        val app = dependencies.get<Application>()
        val device = dependencies.get<AndroidDeviceControl>()
        val groups = dependencies.get<AndroidProcessGroups>()
        val installer = dependencies.get<AgentInstaller>()
        val storage = dependencies.get<AgentStorage>()
        val owner = device.register(DisplayPolicy.VirtualOnly)
        val session = UUID.randomUUID().toString()
        var process: LinuxProcessId? = null
        try {
            val worker = runBlocking {
                val root = installer.prepare().assertSuccess()
                val native = app.applicationInfo.nativeLibraryDir
                val env = mutableMapOf(
                    "LD_LIBRARY_PATH" to native, "PROOT_LOADER" to "$native/libproot_loader.so",
                    "PROOT_TMP_DIR" to app.cacheDir.absolutePath, "HOME" to "/root",
                    "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                    "TMPDIR" to "/tmp", "SHELL" to "/bin/bash", "LANG" to "C.UTF-8",
                    "APP_NAME" to BuildConfig.APP_NAME, "PHONE_SOCKET" to "/device-control/control.sock",
                    "PHONE_OWNER" to owner, "PHONE_DISPLAY_POLICY" to DisplayPolicy.VirtualOnly.name,
                )
                if (File(native, "libproot_loader32.so").isFile) env["PROOT_LOADER_32"] = "$native/libproot_loader32.so"
                val args = listOf("$native/libproot_exec.so", "--kill-on-exit", "--link2symlink", "-0", "-r", root.absolutePath,
                    "-b", "/dev", "-b", "/proc", "-b", "/sys", "-b", "/:/$HOST_MOUNT_DIRECTORY",
                    "-b", "${storage.workspaceDirectory()}:/workspace", "-b", "${storage.projectsDirectory()}:/projects",
                    "-b", "${storage.homeDirectory()}:/root", "-b", "${storage.temporaryDirectory()}:/tmp",
                    "-b", "${storage.sessionsDirectory()}:/sessions", "-b", "${storage.deviceControlDirectory().absolutePath}:/device-control",
                    "-w", "/opt/com.zoffl.android.bot", "/bin/bash", "-c", "cd -- \"\$1\" && exec /bin/bash -lc \"\$2\"", "scheduled", "/opt/com.zoffl.android.bot", nodeCommand(runtimeScript(), session))
                groups.open(args, env, startImmediately = true).assertSuccess()
            }.also { process = it }
            suspend fun nextLine() = withTimeout(30_000) {
                checkNotNull(groups.nextLine(worker).assertSuccess()) { "The test runtime closed before responding." }
            }
            val initial = (runBlocking { decodeSessionEvent(nextLine()).assertSuccess() } as DecodedWireEvent.Snapshot).snapshot
            val original = AvailableModel("fixture", "original", "Original model")
            val replacement = AvailableModel("fixture", "replacement", "Replacement model")
            val catalog = ProviderCatalog(providers = listOf(ModelProvider("fixture", "Fixture", true, emptyList(), null)),
                models = listOf(original, replacement), defaultModel = modelRefOf(original))
            val components = TestComponents(TestComponentState(
                searchSettings = fixtureSearch("fixture"),
                chat = ChatState.NotStarted(ChatConversationData(cwd = OPEN_CHAT_CWD)).receive(PiSessionEvent.Snapshot(initial)),
                providers = fixtureProvider(catalog),
                device = fixtureDevice(true),
                credentialStatus = storedScreenCredential(),
            ))
            compose.setContent {
                TestApp(onSend = {}, components = components, setDefaultModel = { selection ->
                    val command = buildJsonObject {
                        put("type", "set_default")
                        put("model", buildJsonObject { put("provider", selection.provider); put("modelId", selection.modelId) })
                    }
                    groups.send(worker, "$command\n").assertSuccess()
                    val obj = appJson.parseToJsonElement(nextLine()).jsonObject
                    Result.Success(catalog.copy(defaultModel = ModelRef(obj.getValue("provider").jsonPrimitive.content, obj.getValue("modelId").jsonPrimitive.content)))
                }, onClear = {
                    groups.send(worker, "{\"type\":\"clear\",\"id\":\"clear\"}\n").assertSuccess()
                    val event = (decodeSessionEvent(nextLine()).assertSuccess() as DecodedWireEvent.Snapshot).snapshot
                    components.update { it.copy(chat = it.chat.receive(PiSessionEvent.Snapshot(event))) }
                    true
                })
            }
            compose.onNodeWithText("Open chat").performClick()
            compose.onNodeWithText(original.name).assertIsDisplayed()
            compose.onNodeWithText("Previous answer").assertIsDisplayed()
            pressBack()

            compose.onNodeWithContentDescription("Settings").performClick()
            compose.onNodeWithText("Providers and models").performClick()
            compose.onNodeWithText(original.name).performClick()
            compose.onNodeWithText(replacement.name).performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText(replacement.name).fetchSemanticsNodes()
                    .any { it.config.getOrNull(SemanticsProperties.Selected) == true }
            }
            repeat(3) { pressBack() }

            compose.onNodeWithText("Open chat").performClick()
            compose.onNodeWithText(original.name).assertIsDisplayed()
            compose.onNodeWithText("Previous answer").assertIsDisplayed()
            compose.onNodeWithContentDescription("Clear").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Previous answer").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithText(replacement.name).assertIsDisplayed()
            compose.onNodeWithText(original.name).assertDoesNotExist()
        } finally {
            runBlocking {
                try {
                    process?.let { groups.release(it).assertSuccess() }
                } finally {
                    device.unregister(owner)
                }
            }
            val directory = File(storage.sessionsDirectory(), session)
            assertEquals(storage.sessionsDirectory().canonicalFile, directory.canonicalFile.parentFile)
            if (directory.exists()) assertTrue(directory.deleteRecursively())
        }
    }

    private fun runtimeScript() = """
        import assert from 'node:assert/strict';
        import { createInterface } from 'node:readline';
        import { mock } from 'node:test';
        import { createModels, fauxProvider, fauxAssistantMessage, getSupportedThinkingLevels, clampThinkingLevel } from '@earendil-works/pi-ai';
        import { SettingsManager } from '@earendil-works/pi-coding-agent';
        import { openConversation } from '/opt/com.zoffl.android.bot/durable.mjs';
        import { defaultModel, setDefaultModel } from '/opt/com.zoffl.android.bot/models.mjs';
        import { ConversationCommands } from '/opt/com.zoffl.android.bot/session.mjs';
        import { SessionImages } from '/opt/com.zoffl.android.bot/images.mjs';

        const thinking = { getSupportedThinkingLevels, clampThinkingLevel };
        const faux = fauxProvider({ provider: 'fixture', models: [
          { id: 'original', name: 'Original model', input: ['text', 'image'] },
          { id: 'replacement', name: 'Replacement model', input: ['text', 'image'] },
        ] });
        const models = createModels();
        models.setProvider(faux.provider);
        models.getAvailableSnapshot = () => faux.models;
        models.getModelName = (provider, id) => models.getModel(provider, id)?.name;
        models.refresh = mock.fn(async () => {});
        const directory = process.env.PI_CODING_AGENT_DIR;
        const saved = SettingsManager.create(directory, directory, { projectTrusted: true });
        await setDefaultModel(saved, models, { provider: 'fixture', modelId: 'original' }, thinking);
        const settings = SettingsManager.create(directory, directory, { projectTrusted: true });
        const durable = await openConversation({ cwd: directory, sessionDir: directory, settings, modelRuntime: models, thinking, extensions: [] });
        const events = [];
        const commands = new ConversationCommands(durable, new SessionImages(directory), models, event => events.push(event), error => { throw error; }, thinking);
        const input = createInterface({ input: process.stdin, crlfDelay: Infinity });
        try {
          await durable.resume();
          faux.setResponses([fauxAssistantMessage('Previous answer')]);
          await commands.command({ type: 'prompt', id: 'seed', message: 'Previous question' });
          assert.equal(events.find(event => event.id === 'seed').success, true);
          await durable.conversation.waitForIdle(durable.context);
          console.log(JSON.stringify(await commands.publish()));
          for await (const line of input) {
            const command = JSON.parse(line);
            if (command.type === 'set_default') {
              await setDefaultModel(saved, models, command.model, thinking);
              console.log(JSON.stringify(defaultModel(saved)));
            } else {
              assert.equal(command.type, 'clear');
              await commands.command(command);
              const [snapshot, response] = events.slice(-2);
              assert.equal(response.success, true, response.error);
              console.log(JSON.stringify(snapshot));
            }
          }
        } finally {
          await commands.close();
          await durable.close();
        }
    """.trimIndent()
}
