package com.zoffl.mybot.runtime

import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import android.os.Process as AndroidProcess
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.HiddenHelperCoverageRule
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AgentProcessLauncher
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.stopAgentProcess
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.testDeviceSocketServer
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
        testDeviceSocketServer().directory().assertSuccess()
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
        var process: Process? = null
        try {
            val script = """
                import assert from 'node:assert/strict';
                import { execFileSync } from 'node:child_process';
                import { Type } from 'typebox';
                import { createModels, fauxProvider, fauxAssistantMessage, fauxText, fauxToolCall, getSupportedThinkingLevels, clampThinkingLevel } from '@earendil-works/pi-ai';
                import { SettingsManager } from '@earendil-works/pi-coding-agent';
                import { defineExtension, defineTool, hook, GenerationTask } from '@earendil-works/pi-durable';
                import { createPhoneExtension } from '/opt/mybot/phone.mjs';
                import { openConversation } from '/opt/mybot/durable.mjs';
                import { ConversationCommands } from '/opt/mybot/session.mjs';
                import { SessionImages } from '/opt/mybot/images.mjs';
                import { request } from '/opt/mybot/.agents/skills/device-control/scripts/phone.mjs';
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
                const model = faux.getModel();
                const settings = SettingsManager.inMemory({
                  defaultProvider: model.provider, defaultModel: model.id,
                  retry: { enabled: false }, compaction: { enabled: false },
                }, { projectTrusted: true });
                const phone = createPhoneExtension({ Type, defineExtension, defineTool, hook, GenerationTask,
                  request, displayPolicy: 'VirtualOnly' });
                const durable = await openConversation({ cwd: '/workspace', settings, modelRuntime: models, thinking, extensions: [phone] });
                const commands = new ConversationCommands(durable, new SessionImages(process.env.PI_CODING_AGENT_DIR), models,
                  () => {}, error => { throw error; }, thinking);
                let apps;
                try {
                  faux.setResponses([
                    fauxAssistantMessage([fauxToolCall('phone', { apps: {} })], { stopReason: 'toolUse' }),
                    fauxAssistantMessage([fauxText('OK')]),
                  ]);
                  await durable.resume();
                  const result = await (await durable.conversation.submit({ type: 'input', content: 'Find installed apps.' }, durable.context)).wait(durable.context);
                  assert.equal(result.status, 'done');
                  const tool = (await commands.snapshot()).data.messages.filter(message => message.role === 'toolResult').at(-1);
                  assert.equal(tool.isError, false, JSON.stringify(tool));
                  assert.deepEqual(tool.content.map(block => block.type), ['text']);
                  apps = JSON.parse(tool.content[0].text).apps;
                } finally {
                  await commands.close();
                  await durable.close();
                }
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
                const launched = await call('intent', { component });
                assert.ok(launched.displayId > 0, JSON.stringify(launched));
                assert.equal((await call('status')).owned, true);
                const cli = JSON.parse(execFileSync(process.execPath,
                  ['/opt/mybot/.agents/skills/device-control/scripts/phone.mjs', 'apps', '--query', settingsApp.package],
                  { encoding: 'utf8', env: { ...process.env, PHONE_OWNER: '$lookupOwner' }, timeout: 15000 }));
                assert.equal(cli.ok, true, JSON.stringify(cli));
                assert.ok(cli.result.apps.some(app => app.package === settingsApp.package));
                const secondStatus = await call('status', {}, true);
                assert.equal(secondStatus.active, true);
                assert.equal(secondStatus.owned, false);
                assert.equal((await call('status')).owned, true);
                await call('release');
                console.log('PASS returned component launches and another conversation can look up apps during control');
            """.trimIndent()
            val running = dependencies.get<AgentProcessLauncher>().launch(null, session, owner, "/opt/mybot",
                listOf("/usr/local/bin/node", "--input-type=module", "--eval", script)).assertSuccess()
            process = running
            coroutineScope {
                val output = async(Dispatchers.IO) { running.inputStream.bufferedReader().use { it.readText() } }
                val errors = async(Dispatchers.IO) { running.errorStream.bufferedReader().use { it.readText() } }
                val exited = withContext(Dispatchers.IO) { running.waitFor(120, TimeUnit.SECONDS) }
                if (!exited) stopAgentProcess(running).assertSuccess()
                val stdout = output.await()
                val stderr = errors.await()
                assertTrue("Packaged app lookup timed out: $stderr", exited)
                assertEquals("$stdout\n$stderr", 0, running.exitValue())
                assertTrue(stdout, "PASS returned component launches" in stdout)
                println(stdout.trim())
            }
        } finally {
            process?.let { if (it.isAlive) stopAgentProcess(it).assertSuccess() }
            device.unregister(owner).join()
            device.unregister(lookupOwner).join()
            val directory = File(storage.sessions, session)
            assertEquals(storage.sessions.canonicalFile, directory.canonicalFile.parentFile)
            if (directory.exists()) assertTrue(directory.deleteRecursively())
        }
    }
}
