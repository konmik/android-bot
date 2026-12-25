package com.zoffl.android.bot.runtime

import androidx.test.filters.LargeTest
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.runtime.LinuxProcesses
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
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

        try {
            val script = """
                import assert from 'node:assert/strict';
                import { createModels, fauxProvider, fauxAssistantMessage, getSupportedThinkingLevels, clampThinkingLevel } from '@earendil-works/pi-ai';
                import { SettingsManager } from '@earendil-works/pi-coding-agent';
                import { openConversation } from '/opt/com.zoffl.android.bot/durable.mjs';
                import { ConversationCommands } from '/opt/com.zoffl.android.bot/session.mjs';
                import { SessionImages } from '/opt/com.zoffl.android.bot/images.mjs';
                const faux = fauxProvider({ models: [
                  { id: 'first', input: ['text', 'image'] },
                  { id: 'second', name: 'Second test model', reasoning: true, input: ['text', 'image'] },
                ] });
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
                const durable = await openConversation({ cwd: '/workspace', sessionDir: process.env.PI_CODING_AGENT_DIR, settings, modelRuntime: models, thinking, extensions: [] });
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
                  await durable.conversation.configure({ thinkingLevel: 'high' }, durable.context);
                  await commands.command({ id: 'switch', type: 'set_model', model: selected });
                  const reply = events.at(-1);
                  assert.equal(reply.id, 'switch');
                  assert.equal(reply.success, true);
                  assert.equal(reply.data, undefined);
                  const published = events.at(-2);
                  const agent = await durable.conversation.agent(durable.context);
                  assert.equal(published.type, 'snapshot');
                  assert.deepEqual(published.data.model, selected);
                  assert.deepEqual(published.data.model, agent.model);
                  assert.equal(published.data.modelName, 'Second test model');
                  assert.equal(published.data.thinkingLevel, 'high');
                  assert.equal(published.data.thinkingLevel, agent.thinkingLevel);
                  console.log('PASS current model and effort are visible while watch delivery is blocked');
                  response.resolve();
                  await durable.conversation.waitForIdle(durable.context);
                  assert.equal((await commands.publish()).data.isBusy, false);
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
            val stdout = runGuestCommand(dependencies.get<LinuxProcesses>(), "/opt/com.zoffl.android.bot", owner, nodeCommand(script, session), 120_000)
            assertTrue(stdout, "PASS current model and effort are visible" in stdout)
            assertTrue(stdout, "PASS idle steering is rejected" in stdout)
            assertTrue(stdout, "PASS shutdown waits" in stdout)
            println(stdout.trim())
        } finally {
            device.unregister(owner)
            val directory = File(storage.sessionsDirectory(), session)
            assertEquals(storage.sessionsDirectory().canonicalFile, directory.canonicalFile.parentFile)
            if (directory.exists()) assertTrue(directory.deleteRecursively())
        }
    }
}
