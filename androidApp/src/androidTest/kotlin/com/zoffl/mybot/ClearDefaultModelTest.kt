package com.zoffl.mybot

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
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.LinuxProcessId
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ref
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.runtime.nodeCommand
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.receive
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.projects.OPEN_CHAT_CWD
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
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
        val device = dependencies.get<AndroidDeviceControl>()
        val processes = dependencies.get<LinuxProcesses>()
        val storage = dependencies.get<AgentStorage>()
        val owner = device.register(DisplayPolicy.VirtualOnly)
        val session = UUID.randomUUID().toString()
        var process: LinuxProcessId? = null
        try {
            val worker = runBlocking {
                processes.prepareShell("/opt/mybot", nodeCommand(runtimeScript(), session), owner, DisplayPolicy.VirtualOnly).assertSuccess()
            }.also { process = it }
            processes.start(worker, closeInput = false).assertSuccess()
            suspend fun nextLine() = withTimeout(30_000) {
                checkNotNull(processes.nextLine(worker).assertSuccess()) { "The test runtime closed before responding." }
            }
            val initial = runBlocking { decodeSessionEvent(nextLine()).assertSuccess() }
            val original = AvailableModel("fixture", "original", "Original model")
            val replacement = AvailableModel("fixture", "replacement", "Replacement model")
            val catalog = ProviderCatalog(providers = listOf(ModelProvider("fixture", "Fixture", true, emptyList(), null)),
                models = listOf(original, replacement), defaultModel = original.ref)
            val components = TestComponents(TestComponentState(
                searchSettings = fixtureSearch("fixture"),
                chat = ChatState(cwd = OPEN_CHAT_CWD).receive(initial),
                providers = fixtureProvider(catalog),
                device = fixtureDevice(true),
                credentialStatus = storedScreenCredential(),
            ))
            compose.setContent {
                TestApp(onSend = {}, components = components, setDefaultModel = { selection ->
                    val command = buildJsonObject {
                        put("type", "set_default")
                        put("model", appJson.encodeToJsonElement(ModelRef.serializer(), selection))
                    }
                    processes.send(worker, "$command\n").assertSuccess()
                    Result.Success(catalog.copy(defaultModel = appJson.decodeFromString<ModelRef>(nextLine())))
                }, onChatControl = { control ->
                    assertEquals(ChatControl.Clear, control)
                    processes.send(worker, "{\"type\":\"clear\",\"id\":\"clear\"}\n").assertSuccess()
                    val event = decodeSessionEvent(nextLine()).assertSuccess()
                    components.update { it.copy(chat = it.chat.receive(event)) }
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
                    process?.let { processes.release(it).assertSuccess() }
                } finally {
                    device.unregister(owner).join()
                }
            }
            val directory = File(storage.sessions, session)
            assertEquals(storage.sessions.canonicalFile, directory.canonicalFile.parentFile)
            if (directory.exists()) assertTrue(directory.deleteRecursively())
        }
    }

    private fun runtimeScript() = """
        import assert from 'node:assert/strict';
        import { createInterface } from 'node:readline';
        import { mock } from 'node:test';
        import { createModels, fauxProvider, fauxAssistantMessage, getSupportedThinkingLevels, clampThinkingLevel } from '@earendil-works/pi-ai';
        import { SettingsManager } from '@earendil-works/pi-coding-agent';
        import { openConversation } from '/opt/mybot/durable.mjs';
        import { defaultModel, setDefaultModel } from '/opt/mybot/models.mjs';
        import { ConversationCommands } from '/opt/mybot/session.mjs';
        import { SessionImages } from '/opt/mybot/images.mjs';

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
