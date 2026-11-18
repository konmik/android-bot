package com.zoffl.mybot.runtime

import androidx.test.filters.LargeTest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AgentProcessLauncher
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.stopAgentProcess
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.context.GlobalContext

@LargeTest
class ConversationStateTest {
    @Test
    fun readsCurrentStateWhileWatchDeliveryIsBlocked() = runBlocking {
        val dependencies = GlobalContext.get()
        val device = dependencies.get<AndroidDeviceControl>()
        val storage = dependencies.get<AgentStorage>()
        val owner = device.register(DisplayPolicy.VirtualOnly)
        val session = UUID.randomUUID().toString()
        var process: Process? = null
        try {
            val script = """
                import assert from 'node:assert/strict';
                import { createModels, fauxProvider, fauxAssistantMessage, getSupportedThinkingLevels, clampThinkingLevel } from '@earendil-works/pi-ai';
                import { SettingsManager } from '@earendil-works/pi-coding-agent';
                import { openConversation } from '/opt/mybot/durable.mjs';
                import { ConversationCommands } from '/opt/mybot/session.mjs';
                import { SessionImages } from '/opt/mybot/images.mjs';
                const faux = fauxProvider({ models: [
                  { id: 'first', input: ['text', 'image'] },
                  { id: 'second', input: ['text', 'image'] },
                ] });
                const models = createModels();
                const thinking = { getSupportedThinkingLevels, clampThinkingLevel };
                models.setProvider(faux.provider);
                models.getAvailableSnapshot = () => faux.models;
                const model = faux.getModel();
                const settings = SettingsManager.inMemory({
                  defaultProvider: model.provider, defaultModel: model.id,
                  retry: { enabled: false }, compaction: { enabled: false },
                }, { projectTrusted: true });
                const durable = await openConversation({ cwd: '/workspace', settings, modelRuntime: models, thinking, extensions: [] });
                const events = [];
                const failures = [];
                const commands = new ConversationCommands(durable, new SessionImages(process.env.PI_CODING_AGENT_DIR), models,
                  event => events.push(event), error => failures.push(error), thinking);
                const delivery = Promise.withResolvers();
                const blocked = Promise.withResolvers();
                const response = Promise.withResolvers();
                const requested = Promise.withResolvers();
                faux.setResponses([async () => {
                  requested.resolve();
                  await response.promise;
                  return fauxAssistantMessage('Done');
                }, fauxAssistantMessage('Unexpected extra run')]);
                durable.view.start(async call => {
                  if (call.kind === 'value' && call.value.docs['pi.live']?.run) {
                    blocked.resolve();
                    await delivery.promise;
                  }
                });
                try {
                  await commands.command({ id: 'prompt', type: 'prompt', message: 'Start a run.' });
                  assert.equal(events.find(event => event.id === 'prompt').success, true);
                  await Promise.all([blocked.promise, requested.promise]);
                  const selected = { provider: model.provider, modelId: 'second' };
                  await commands.command({ id: 'switch', type: 'set_model', model: selected });
                  assert.equal(events.find(event => event.id === 'switch').success, true);
                  await commands.command({ id: 'model', type: 'get_state' });
                  assert.deepEqual(events.find(event => event.id === 'model').data.model, selected);
                  assert.deepEqual((await durable.conversation.agent(durable.context)).model, selected);
                  console.log('PASS current model is visible while notification delivery is blocked');
                  response.resolve();
                  await durable.conversation.waitForIdle(durable.context);
                  await commands.command({ id: 'idle', type: 'get_state' });
                  assert.equal(events.find(event => event.id === 'idle').data.isBusy, false);
                  const calls = faux.state.callCount;
                  await commands.command({ id: 'steer', type: 'steer', message: 'This run has already ended.' });
                  assert.equal(events.find(event => event.id === 'steer').success, false);
                  await durable.conversation.waitForIdle(durable.context);
                  assert.equal(faux.state.callCount, calls);
                  assert.deepEqual(failures, []);
                  console.log('PASS idle steering is rejected without starting another run');
                } finally {
                  response.resolve();
                  delivery.resolve();
                  const publication = commands.publish().then(() => null, error => error);
                  await commands.close();
                  await durable.close();
                  assert.equal(await publication, null);
                  console.log('PASS shutdown waits for in-flight publication');
                }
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
                assertTrue("Conversation state test timed out: $stderr", exited)
                assertEquals("$stdout\n$stderr", 0, running.exitValue())
                assertTrue(stdout, "PASS current model is visible" in stdout)
                assertTrue(stdout, "PASS idle steering is rejected" in stdout)
                assertTrue(stdout, "PASS shutdown waits" in stdout)
                println(stdout.trim())
            }
        } finally {
            process?.let { if (it.isAlive) stopAgentProcess(it).assertSuccess() }
            device.unregister(owner).join()
            val directory = File(storage.sessions, session)
            assertEquals(storage.sessions.canonicalFile, directory.canonicalFile.parentFile)
            if (directory.exists()) assertTrue(directory.deleteRecursively())
        }
    }
}
