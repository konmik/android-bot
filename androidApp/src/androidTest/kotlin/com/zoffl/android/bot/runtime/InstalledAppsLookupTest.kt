package com.zoffl.android.bot.runtime

import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import android.os.Process as AndroidProcess
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.HiddenHelperCoverageRule
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.runtime.LinuxProcesses
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.testDeviceSocketGateway
import java.io.File
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.koin.core.context.GlobalContext

@LargeTest
class InstalledAppsLookupTest {
    @get:Rule
    val helperCoverage = HiddenHelperCoverageRule()

    @Test
    fun packagedPhoneFindsInstalledAppsAndLaunchesTheReturnedComponent() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val port = InstrumentationRegistry.getArguments().getString("adbPort", "5555").toInt()
        helperCoverage.connect(port, automation).assertSuccess()
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        val user = AndroidProcess.myUid() / 100000
        val installed = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("pm list packages --user $user"))
            .bufferedReader().use { reader ->
                reader.readLines().filter { it.startsWith("package:") }.map { it.removePrefix("package:") }.sorted()
            }
        assertTrue(installed.isNotEmpty())
        val dependencies = GlobalContext.get()
        val device = dependencies.get<AndroidDeviceControl>()
        val storage = dependencies.get<AgentStorage>()
        val owner = device.register(DisplayPolicy.VirtualOnly)
        val lookupOwner = device.register(DisplayPolicy.VirtualOnly)
        val session = UUID.randomUUID().toString()

        try {
            val script = """
                import assert from 'node:assert/strict';
                import { execFileSync } from 'node:child_process';
                import { createModels, fauxProvider, fauxAssistantMessage, fauxText, fauxToolCall, getSupportedThinkingLevels, clampThinkingLevel } from '@earendil-works/pi-ai';
                import { SettingsManager } from '@earendil-works/pi-coding-agent';
                import { defineExtension, hook, ToolTask } from '@earendil-works/pi-durable';
                import { createScreenshotAttachmentExtension } from '/opt/com.zoffl.android.bot/screenshots.mjs';
                import { openConversation } from '/opt/com.zoffl.android.bot/durable.mjs';
                import { ConversationCommands } from '/opt/com.zoffl.android.bot/session.mjs';
                import { SessionImages } from '/opt/com.zoffl.android.bot/images.mjs';
                import { request } from '/opt/com.zoffl.android.bot/.agents/skills/device-control/scripts/control.mjs';
                const control = '/opt/com.zoffl.android.bot/.agents/skills/device-control/scripts/control.mjs';
                async function call(command, args = {}, lookup = false) {
                  const response = await request({ command, args, timeoutMs: command === 'intent' ? 45000 : 10000 },
                    lookup ? { owner: '$lookupOwner' } : {});
                  assert.equal(response.ok, true, JSON.stringify(response));
                  return response.result;
                }
                const before = await call('status');
                assert.equal(before.active, false);
                const faux = fauxProvider();
                const models = createModels();
                const thinking = { getSupportedThinkingLevels, clampThinkingLevel };
                models.setProvider(faux.provider);
                models.getAvailableSnapshot = () => faux.models;
                models.getModelName = (provider, id) => models.getModel(provider, id)?.name;
                const model = faux.getModel();
                const settings = SettingsManager.inMemory({
                  defaultProvider: model.provider, defaultModel: model.id,
                  retry: { enabled: false }, compaction: { enabled: false },
                }, { projectTrusted: true });
                const screenshots = createScreenshotAttachmentExtension({ defineExtension, hook, ToolTask });
                const durable = await openConversation({ cwd: '/workspace', sessionDir: process.env.PI_CODING_AGENT_DIR, settings, modelRuntime: models, thinking, extensions: [screenshots] });
                const commands = new ConversationCommands(durable, new SessionImages(process.env.PI_CODING_AGENT_DIR), models,
                  () => {}, error => { throw error; }, thinking);
                try {
                  const agent = await durable.conversation.agent(durable.context);
                  assert.equal(agent.tools.some(tool => tool.name === 'phone'), false, JSON.stringify(agent.tools.map(tool => tool.name)));
                  assert.equal(agent.tools.some(tool => tool.name === 'subagent'), false, JSON.stringify(agent.tools.map(tool => tool.name)));
                  assert.equal(agent.tools.some(tool => tool.name === 'bash'), true, JSON.stringify(agent.tools.map(tool => tool.name)));
                  faux.setResponses([
                    fauxAssistantMessage([fauxToolCall('bash', { command: control + ' apps' })], { stopReason: 'toolUse' }),
                    fauxAssistantMessage([fauxText('OK')]),
                  ]);
                  await durable.resume();
                  const result = await (await durable.conversation.submit({ type: 'input', content: 'Find installed apps.' }, durable.context)).wait(durable.context);
                  assert.equal(result.status, 'done');
                  const tool = (await commands.publish()).data.messages.filter(message => message.role === 'toolResult').at(-1);
                  assert.equal(tool.toolName, 'bash');
                  assert.equal(tool.isError, false, JSON.stringify(tool));
                  assert.deepEqual(tool.content.map(block => block.type), ['text']);
                  const appsResponse = JSON.parse(tool.content[0].text);
                  assert.equal(appsResponse.ok, true, tool.content[0].text);
                  const apps = appsResponse.result.apps;
                  assert.deepEqual(apps.map(app => app.package).sort(), ${JSONArray(installed)});
                  assert.equal((await call('status')).active, false);
                  assert.ok(apps.some(app => app.launchers.length === 0));
                  const settingsApp = apps.find(app => app.package === 'com.android.settings');
                  assert.ok(settingsApp?.launchers.length > 0, JSON.stringify(settingsApp));
                  const named = await call('apps', { query: settingsApp.name.toUpperCase() });
                  assert.ok(named.apps.some(app => app.package === settingsApp.package));
                  const byPackage = await call('apps', { query: settingsApp.package.toUpperCase() });
                  assert.ok(byPackage.apps.some(app => app.package === settingsApp.package));
                  assert.deepEqual((await call('apps', { query: 'not-an-installed-app-73824' })).apps, []);
                  const invalid = await request({ command: 'apps', args: { query: 5 }, timeoutMs: 10000 });
                  assert.equal(invalid.ok, false);
                  assert.equal(invalid.error.code, 'invalid_arguments');
                  console.log('PASS packaged phone lookup matches Android inventory without taking control');
                  const component = settingsApp.launchers[0].component;
                  const batchJson = JSON.stringify([{ command: 'intent', component }]).replaceAll("'", "'\\''");
                  faux.setResponses([
                    fauxAssistantMessage([fauxToolCall('bash', { command: control + " batch '" + batchJson + "'" })], { stopReason: 'toolUse' }),
                    fauxAssistantMessage([fauxText('Launched')]),
                  ]);
                  const batchResult = await (await durable.conversation.submit({ type: 'input', content: 'Open settings.' }, durable.context)).wait(durable.context);
                  assert.equal(batchResult.status, 'done');
                  const batchTool = (await commands.publish()).data.messages.filter(message => message.role === 'toolResult').at(-1);
                  assert.equal(batchTool.toolName, 'bash');
                  assert.equal(batchTool.isError, false, JSON.stringify(batchTool));
                  assert.deepEqual(batchTool.content.map(block => block.type), ['text', 'image']);
                  assert.equal(batchTool.content[1].mimeType, 'image/png');
                  assert.ok(batchTool.content[1].path, JSON.stringify(batchTool.content[1]));
                  const batchResponse = JSON.parse(batchTool.content[0].text);
                  assert.equal(batchResponse.ok, true, batchTool.content[0].text);
                  const launched = batchResponse.result.results.find(item => item.command === 'intent')?.result;
                  assert.ok(launched?.displayId > 0, JSON.stringify(batchResponse));
                  assert.equal((await call('status')).owned, true);
                  const cli = JSON.parse(execFileSync(process.execPath,
                    [control, 'apps', '--query', settingsApp.package],
                    { encoding: 'utf8', env: { ...process.env, PHONE_OWNER: '$lookupOwner' }, timeout: 15000 }));
                  assert.equal(cli.ok, true, JSON.stringify(cli));
                  assert.ok(cli.result.apps.some(app => app.package === settingsApp.package));
                  const secondStatus = await call('status', {}, true);
                  assert.equal(secondStatus.active, true);
                  assert.equal(secondStatus.owned, false);
                  assert.equal((await call('status')).owned, true);
                  await call('release');
                  console.log('PASS returned component launches and another conversation can look up apps during control');
                } finally {
                  await commands.close();
                  await durable.close();
                }
            """.trimIndent()
            val stdout = runGuestCommand(dependencies.get<LinuxProcesses>(), "/opt/com.zoffl.android.bot", owner, nodeCommand(script, session), 120_000)
            assertTrue(stdout, "PASS returned component launches" in stdout)
            println(stdout.trim())
        } finally {
            testDeviceSocketGateway().release(socketRetention)
            device.unregister(owner)
            device.unregister(lookupOwner)
            val directory = File(storage.sessionsDirectory(), session)
            assertEquals(storage.sessionsDirectory().canonicalFile, directory.canonicalFile.parentFile)
            if (directory.exists()) assertTrue(directory.deleteRecursively())
        }
    }
}
