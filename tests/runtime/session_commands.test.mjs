import assert from "node:assert/strict";
import { mock, test } from "node:test";
import { ConversationCommands, workingStatus } from "../../scripts/runtime/environment/session.mjs";

function fixture(busy = true) {
  const settled = Promise.withResolvers();
  const context = {};
  const events = [];
  const agent = { model: { provider: "provider", modelId: "model" }, thinkingLevel: "off" };
  const view = { value: { entries: [], docs: { "pi.live": busy ? { run: "run" } : {} } } };
  const conversation = {
    watch: mock.fn(async () => ({ value: structuredClone(view.value), stop: mock.fn(async () => ({ kind: "stopped" })) })),
    agent: mock.fn(async () => structuredClone(agent)),
    context: mock.fn(async () => ({ entries: view.value.entries })),
    submit: mock.fn(async () => ({ wait: mock.fn(() => settled.promise) })),
    abort: mock.fn(async () => { view.value.docs["pi.live"] = {}; }),
    reset: mock.fn(async () => { view.value.entries = []; }),
    configure: mock.fn(async change => { Object.assign(agent, change); }),
  };
  const images = { prompt: mock.fn((text, images) => images?.length ? [{ type: "text", text }, ...images] : text), messages: mock.fn(messages => messages) };
  const runtime = {
    refresh: mock.fn(async () => {}),
    getModel: mock.fn(() => ({ input: ["text", "image"] })),
    getModelName: mock.fn((provider, modelId) => `${provider}/${modelId} display name`),
  };
  const durable = { conversation, context, view, fitPromptImages: mock.fn(async content => content), reset: mock.fn(() => conversation.reset(undefined, context)) };
  const commands = new ConversationCommands(durable, images, runtime, event => events.push(event), error => events.push({ type: "fatal", error: error.message }));
  return { commands, durable, conversation, context, images, runtime, events, view, agent, settled };
}

test("steering uses public durable admission and acknowledges before the run finishes", async () => {
  const f = fixture();
  await f.commands.command({ id: "steer-1", type: "steer", message: "Use pnpm" });
  assert.deepEqual(f.conversation.submit.mock.calls[0].arguments, [{ type: "input", content: "Use pnpm", whenBusy: "steer", whenIdle: "reject" }, f.context]);
  assert.deepEqual(f.events[0], { id: "steer-1", type: "response", command: "steer", success: true, data: { disposition: "accepted" } });
  assert.equal(f.events.at(-1).data.isBusy, true);
  await f.commands.command({ id: "abort-1", type: "abort" });
  assert.equal(f.conversation.abort.mock.callCount(), 1);
  assert.equal(f.events.find(event => event.id === "abort-1").success, true);
  await f.commands.close();
  f.settled.resolve({ status: "unanswered", reason: "aborted" });
});

test("initial prompts reject busy admission and steering preserves image content", async () => {
  const f = fixture();
  const image = { type: "image", data: "image-bytes", mimeType: "image/png" };
  await f.commands.command({ id: "steer-image", type: "steer", message: "Inspect", images: [image] });
  assert.deepEqual(f.conversation.submit.mock.calls[0].arguments[0].content, [{ type: "text", text: "Inspect" }, image]);
  const idle = fixture(false);
  await idle.commands.command({ id: "prompt", type: "prompt", message: "Hello" });
  assert.equal(idle.conversation.submit.mock.calls[0].arguments[0].whenBusy, "reject");
  await f.commands.close();
  await idle.commands.close();
});

test("fitted prompt images replace raw attachments before submission", async () => {
  const f = fixture(false);
  const raw = { type: "image", data: "raw-bytes", mimeType: "image/png" };
  const resized = { type: "image", data: "fit-bytes", mimeType: "image/jpeg" };
  const fittedContent = [{ type: "text", text: "Inspect" }, resized, { type: "text", text: "Resized to 1000x800." }];
  f.durable.fitPromptImages = mock.fn(async () => fittedContent);
  await f.commands.command({ id: "fit-image", type: "prompt", message: "Inspect", images: [raw] });
  assert.equal(f.durable.fitPromptImages.mock.callCount(), 1);
  assert.deepEqual(f.conversation.submit.mock.calls[0].arguments[0].content, fittedContent);
  await f.commands.close();
});

test("closing while fitting prompt images rejects without submitting", async () => {
  const f = fixture(false);
  const started = Promise.withResolvers();
  const release = Promise.withResolvers();
  const raw = { type: "image", data: "raw-bytes", mimeType: "image/png" };
  f.durable.fitPromptImages = mock.fn(async content => {
    started.resolve();
    await release.promise;
    return content;
  });
  const pending = f.commands.command({ id: "fit-close", type: "prompt", message: "Inspect", images: [raw] });
  await started.promise;
  await f.commands.close();
  release.resolve();
  await pending;
  assert.equal(f.conversation.submit.mock.callCount(), 0);
  assert.equal(f.events.at(-1).success, false);
  assert.match(f.events.at(-1).error, /closed/);
});

test("a stale steering action is rejected without starting another run", async () => {
  const f = fixture(false);
  await f.commands.command({ id: "late", type: "steer", message: "Too late" });
  assert.equal(f.conversation.submit.mock.callCount(), 0);
  assert.equal(f.events[0].command, "steer");
  assert.equal(f.events[0].success, false);
});

test("native steering rejection preserves the active conversation and command identity", async () => {
  const f = fixture();
  f.conversation.submit.mock.mockImplementation(async () => { throw new Error("The input was rejected."); });
  await f.commands.command({ id: "rejected", type: "steer", message: "Keep this draft" });
  assert.deepEqual(f.events[0], { id: "rejected", type: "response", command: "steer", success: false, error: "The input was rejected." });
  assert.equal((await f.commands.publish()).data.isBusy, true);
});

test("unsupported images reject steering before public submission", async () => {
  const f = fixture();
  f.runtime.getModel.mock.mockImplementation(() => ({ input: ["text"] }));
  await f.commands.command({ id: "image", type: "steer", message: "Inspect", images: [{ path: "image.png" }] });
  assert.equal(f.conversation.submit.mock.callCount(), 0);
  assert.match(f.events[0].error, /does not support images/);
});

test("late submission failures become visible without hiding history", async () => {
  const f = fixture();
  f.view.value.entries.push({ id: "previous", model: [{ role: "user", content: "Earlier message" }] });
  await f.commands.command({ id: "steer", type: "steer", message: "Continue" });
  f.settled.resolve({ status: "unanswered", reason: "model_error", detail: "Provider unavailable" });
  await f.settled.promise;
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(f.events.at(-1).error, "Provider unavailable");
  assert.equal(f.events.at(-1).data.messages[0].content, "Earlier message");
});

test("closed command owners reject new input and ignore late settlement", async () => {
  const f = fixture();
  await f.commands.command({ id: "steer", type: "steer", message: "Continue" });
  await f.commands.close();
  f.settled.resolve({ status: "unanswered", reason: "model_error", detail: "Late error" });
  await f.settled.promise;
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(f.events.some(event => event.error === "Late error"), false);
  await f.commands.command({ id: "closed", type: "steer", message: "No" });
  assert.match(f.events.at(-1).error, /closed/);
});

test("public live state selects Pi status in its exact priority order", () => {
  const live = {
    run: { taskId: 1 },
    generation: { attempt: 2, retry: { at: 2500, error: "Service unavailable" }, deferred: { pollAt: 3000 } },
    compactions: [{ trigger: "overflow", attempt: 1, retry: { at: 4000, error: "Compaction unavailable" } }],
    tools: [{ name: "read", status: "running" }],
  };
  assert.deepEqual(workingStatus(live), {
    activity: "retrying", message: "Retrying (attempt 3): Service unavailable", attempt: 3, retryAt: 2500,
  });
  delete live.generation.retry;
  assert.deepEqual(workingStatus(live), {
    activity: "waiting", message: "Waiting for deferred response...", pollAt: 3000,
  });
  delete live.generation.deferred;
  assert.deepEqual(workingStatus(live), {
    activity: "retrying", message: "Retrying overflow compaction (attempt 2)...", reason: "overflow", attempt: 2, retryAt: 4000,
  });
  delete live.compactions[0].retry;
  assert.deepEqual(workingStatus(live), {
    activity: "compacting", message: "Compacting (overflow)...", reason: "overflow",
  });
  live.compactions = [];
  assert.deepEqual(workingStatus(live), {
    activity: "running_tool", message: "Running read...", toolName: "read",
  });
  live.tools[0].status = "done";
  assert.deepEqual(workingStatus(live), { activity: "working", message: "Working..." });
  delete live.run;
  assert.deepEqual(workingStatus(live), { activity: "idle", message: "" });
});

test("only the first compaction and first running tool determine the status", () => {
  assert.deepEqual(workingStatus({ compactions: [
    { trigger: "manual", attempt: 0 },
    { trigger: "threshold", attempt: 2, retry: { at: 1000, error: "Unavailable" } },
  ] }), { activity: "compacting", message: "Compacting (manual)...", reason: "manual" });
  assert.deepEqual(workingStatus({ tools: [
    { name: "pending", status: "pending" },
    { name: "finished", status: "done" },
    { name: "bash", status: "running" },
    { name: "read", status: "running" },
  ] }), { activity: "running_tool", message: "Running bash...", toolName: "bash" });
});

test("queued input stays busy without inventing a Pi status indicator", async () => {
  const f = fixture(false);
  f.view.value.docs["pi.inbox"] = { items: [{ id: 1, mode: "input" }] };
  const event = await f.commands.publish();
  assert.equal(event.data.activity, "idle");
  assert.equal(event.data.activityMessage, "");
  assert.equal(event.data.isBusy, true);
  assert.equal(event.data.isStreaming, true);
});

test("published status metadata comes only from the selected activity", async () => {
  const f = fixture();
  const live = f.view.value.docs["pi.live"];
  live.generation = { attempt: 1, retry: { at: 1000, error: "Generation failed" }, deferred: { pollAt: 2000 } };
  live.compactions = [{ trigger: "overflow", attempt: 3, retry: { at: 5000 } }];
  const retry = await f.commands.publish();
  assert.equal(retry.data.activityMessage, "Retrying (attempt 2): Generation failed");
  assert.equal(retry.attempt, 2);
  assert.equal(retry.delayMs, 0);
  assert.equal(retry.reason, undefined);
  assert.equal(retry.pollAt, undefined);
  delete live.generation.retry;
  const waiting = await f.commands.publish();
  assert.equal(waiting.data.activity, "waiting");
  assert.equal(waiting.pollAt, 2000);
  assert.equal(waiting.reason, undefined);
  assert.equal(waiting.attempt, undefined);
  assert.equal(waiting.delayMs, undefined);
  live.generation = {};
  live.compactions = [];
  live.tools = [{ name: "bash", status: "running" }];
  assert.equal((await f.commands.publish()).toolName, "bash");
  f.view.value.docs["pi.live"] = {};
  const idle = await f.commands.publish();
  assert.equal(idle.data.activityMessage, "");
  for (const key of ["reason", "attempt", "delayMs", "pollAt", "toolName"]) assert.equal(idle[key], undefined);
});

test("publication failure after admission does not reject an already accepted input", async () => {
  const f = fixture();
  f.images.messages.mock.mockImplementation(() => { throw new Error("Image publication failed"); });
  await assert.rejects(f.commands.command({ id: "steer", type: "steer", message: "Accepted" }), /Image publication failed/);
  assert.equal(f.events.filter(event => event.type === "response").length, 1);
  assert.equal(f.events[0].success, true);
  await f.commands.close();
});


test("stop publishes idle native history without resetting the conversation", async () => {
  const f = fixture();
  f.view.value.entries.push({ id: "saved", model: [{ role: "user", content: "Saved history" }] });
  await f.commands.command({ id: "stop", type: "abort" });
  const [state, reply] = f.events;
  assert.equal(state.type, "snapshot");
  assert.equal(state.data.isBusy, false);
  assert.equal(state.data.messages[0].content, "Saved history");
  assert.deepEqual(reply, { id: "stop", type: "response", command: "abort", success: true });
  assert.equal(f.conversation.reset.mock.callCount(), 0);
});

test("clear waits for the complete durable reset before acknowledging empty native history", async () => {
  const f = fixture();
  const aborting = Promise.withResolvers();
  const abortEntered = Promise.withResolvers();
  const resetting = Promise.withResolvers();
  const entered = Promise.withResolvers();
  f.view.value.entries.push({ id: "saved", model: [{ role: "user", content: "Saved history" }] });
  f.conversation.abort.mock.mockImplementation(async () => {
    abortEntered.resolve();
    await aborting.promise;
    f.view.value.docs["pi.live"] = {};
  });
  f.durable.reset.mock.mockImplementation(async () => {
    assert.equal((await f.commands.publish()).data.isBusy, false);
    entered.resolve();
    await resetting.promise;
    await f.conversation.reset(undefined, f.context);
  });
  const clear = f.commands.command({ id: "clear", type: "clear" });
  await abortEntered.promise;
  assert.equal(f.events.some(event => event.id === "clear"), false);
  assert.equal((await f.commands.publish()).data.isBusy, true);
  aborting.resolve();
  await entered.promise;
  assert.equal(f.events.some(event => event.id === "clear"), false);
  assert.equal((await f.commands.publish()).data.messages[0].content, "Saved history");
  resetting.resolve();
  await clear;
  const [state, reply] = f.events.slice(-2);
  assert.equal(state.type, "snapshot");
  assert.deepEqual(state.data.messages, []);
  assert.equal(state.data.historyCursor, null);
  assert.equal(state.data.hasOlderMessages, false);
  assert.equal(state.data.isBusy, false);
  assert.deepEqual(reply, { id: "clear", type: "response", command: "clear", success: true });
});

test("failed durable reset reports failure and preserves the current native history", async () => {
  const f = fixture(false);
  f.view.value.entries.push({ id: "saved", model: [{ role: "user", content: "Saved history" }] });
  const history = (await f.commands.publish()).data;
  f.durable.reset.mock.mockImplementation(async () => { throw new Error("Resource reload rejected"); });
  await f.commands.command({ id: "clear", type: "clear" });
  assert.deepEqual(f.events.find(event => event.id === "clear"), {
    id: "clear", type: "response", command: "clear", success: false, error: "Resource reload rejected",
  });
  assert.deepEqual((await f.commands.publish()).data, history);
});

test("failed native reset reports failure and preserves the current native history", async () => {
  const f = fixture(false);
  f.view.value.entries.push({ id: "saved", model: [{ role: "user", content: "Saved history" }] });
  const history = (await f.commands.publish()).data;
  f.conversation.reset.mock.mockImplementation(async () => { throw new Error("Reset rejected"); });
  await f.commands.command({ id: "clear", type: "clear" });
  assert.deepEqual(f.events.find(event => event.id === "clear"), {
    id: "clear", type: "response", command: "clear", success: false, error: "Reset rejected",
  });
  assert.deepEqual((await f.commands.publish()).data, history);
});


test("snapshots use active context beyond the watch window and exclude reset history", async () => {
  const f = fixture(false);
  f.view.value.entries.push({ id: "old", model: [{ role: "user", content: "Before reset" }] });
  const entries = Array.from({ length: 120 }, (_, index) => ({
    id: String(index), model: [{ role: "user", content: `Message ${index}` }],
  }));
  f.view.value.entries.push(...entries.slice(-10));
  f.conversation.context.mock.mockImplementation(async () => ({ entries }));
  const latest = await f.commands.publish();
  assert.equal(latest.data.messages.length, 50);
  assert.equal(latest.data.messages[0].content, "Message 70");
  assert.equal(latest.data.hasOlderMessages, true);
  await f.commands.command({ id: "older", type: "load_history", before: latest.data.historyCursor });
  const [older, reply] = f.events.slice(-2);
  assert.equal(older.type, "snapshot");
  assert.equal(older.data.messages.length, 100);
  assert.equal(older.data.messages[0].content, "Message 20");
  assert.equal(older.data.messages.some(message => message.content === "Before reset"), false);
  assert.deepEqual(reply, { id: "older", type: "response", command: "load_history", success: true });
  assert.deepEqual(f.conversation.context.mock.calls[0].arguments, [f.context, { at: "119" }]);
});


test("state reads use current model and activity while notification delivery is delayed", async () => {
  const f = fixture();
  const current = { entries: [], docs: {
    "pi.live": {}, "pi.agent": { model: { provider: "provider", modelId: "stale" }, thinkingLevel: "off" },
  } };
  f.agent.model = { provider: "provider", modelId: "current" };
  f.agent.thinkingLevel = "high";
  f.conversation.watch.mock.mockImplementation(async () => ({ value: current, stop: mock.fn(async () => ({ kind: "stopped" })) }));
  await f.commands.publish();
  assert.deepEqual(f.events[0].data.model, { provider: "provider", modelId: "current" });
  assert.equal(f.events[0].data.modelName, "provider/current display name");
  assert.equal(f.events[0].data.thinkingLevel, "high");
  assert.equal(f.events[0].data.isBusy, false);
  await f.commands.command({ id: "late", type: "steer", message: "Too late" });
  assert.equal(f.events.at(-1).success, false);
  assert.equal(f.conversation.submit.mock.callCount(), 0);

  await f.commands.command({ id: "switch", type: "set_model", model: { provider: "other", modelId: "current" } });
  const [updated, reply] = f.events.slice(-2);
  assert.equal(updated.type, "snapshot");
  assert.deepEqual(updated.data.model, { provider: "other", modelId: "current" });
  assert.equal(updated.data.modelName, "other/current display name");
  assert.deepEqual(reply, { id: "switch", type: "response", command: "set_model", success: true });
});

test("state reads retain their captured model and transcript when the conversation advances", async () => {
  const f = fixture(false);
  const entry = { id: "captured", model: [{ role: "user", content: "Captured history" }] };
  f.view.value.entries.push(entry);
  f.conversation.context.mock.mockImplementation(async (context, options) => {
    assert.deepEqual(options, { at: "captured" });
    f.view.value = { entries: [], docs: { "pi.live": { run: "new-run" } } };
    f.agent.model = { provider: "provider", modelId: "new-model" };
    f.agent.thinkingLevel = "low";
    return { entries: [entry] };
  });
  const state = await f.commands.publish();
  assert.deepEqual(state.data.model, { provider: "provider", modelId: "model" });
  assert.equal(state.data.modelName, "provider/model display name");
  assert.equal(state.data.thinkingLevel, "off");
  assert.equal(state.data.isBusy, false);
  assert.equal(state.data.messages[0].content, "Captured history");
});

test("an older watch update cannot overwrite the model in a history update", async () => {
  const f = fixture(false);
  const entries = Array.from({ length: 60 }, (_, index) => ({
    id: String(index), model: [{ role: "user", content: `Message ${index}` }],
  }));
  f.view.value.entries.push(...entries);
  const reading = Promise.withResolvers();
  const release = Promise.withResolvers();
  f.conversation.context.mock.mockImplementation(async () => ({ entries }));
  f.conversation.context.mock.mockImplementationOnce(async () => {
    reading.resolve();
    await release.promise;
    return { entries };
  });

  const watch = f.commands.publish();
  await reading.promise;
  f.agent.model = { provider: "provider", modelId: "new-model" };
  f.agent.thinkingLevel = "high";
  const history = f.commands.command({ id: "history", type: "load_history", before: "entry:10:0" });
  await new Promise(resolve => setImmediate(resolve));
  const eventsWhileBlocked = f.events.length;
  release.resolve();
  await Promise.all([watch, history]);

  assert.equal(eventsWhileBlocked, 0);
  assert.deepEqual(f.events.map(event => event.type), ["snapshot", "snapshot", "response"]);
  assert.equal(f.events[0].data.modelName, "provider/model display name");
  assert.equal(f.events[0].data.thinkingLevel, "off");
  assert.equal(f.events[0].data.messages.length, 50);
  assert.equal(f.events[1].data.modelName, "provider/new-model display name");
  assert.equal(f.events[1].data.thinkingLevel, "high");
  assert.equal(f.events[1].data.messages.length, 60);
  assert.deepEqual(f.events[2], { id: "history", type: "response", command: "load_history", success: true });
});

test("state read failures release their temporary observation", async () => {
  const f = fixture(false);
  f.view.value.entries.push({ id: "saved" });
  const stop = mock.fn(async () => ({ kind: "stopped" }));
  f.conversation.watch.mock.mockImplementation(async () => ({ value: structuredClone(f.view.value), stop }));
  f.conversation.context.mock.mockImplementation(async () => { throw new Error("History read failed"); });
  await assert.rejects(f.commands.publish(), /History read failed/);
  assert.equal(stop.mock.callCount(), 1);
});

test("steering admission rejects a run that ends after the state read", async () => {
  const f = fixture();
  f.conversation.submit.mock.mockImplementation(async draft => {
    if (draft.whenIdle === "reject") throw new Error("The conversation is idle.");
    return { wait: mock.fn(() => f.settled.promise) };
  });
  await f.commands.command({ id: "finished", type: "steer", message: "Too late" });
  assert.equal(f.events[0].success, false);
  assert.match(f.events[0].error, /idle/);
  await f.commands.close();
});

test("close waits for an active publication and prevents sending its result", async () => {
  const f = fixture(false);
  f.view.value.entries.push({ id: "saved" });
  const reading = Promise.withResolvers();
  const started = Promise.withResolvers();
  f.conversation.context.mock.mockImplementation(async () => {
    started.resolve();
    return reading.promise;
  });
  const publication = f.commands.publish();
  await started.promise;
  let closed = false;
  const closing = Promise.resolve(f.commands.close()).then(() => { closed = true; });
  await Promise.resolve();
  await Promise.resolve();
  assert.equal(closed, false);
  reading.resolve({ entries: [] });
  await Promise.all([publication, closing]);
  assert.deepEqual(f.events, []);
});

test("publication after close performs no new conversation reads", async () => {
  const f = fixture(false);
  await f.commands.close();
  await f.commands.publish();
  assert.equal(f.conversation.watch.mock.callCount(), 0);
  assert.deepEqual(f.events, []);
});

test("close joins failed publication reads without hiding their rejection", async () => {
  const f = fixture(false);
  f.view.value.entries.push({ id: "saved" });
  const reading = Promise.withResolvers();
  const started = Promise.withResolvers();
  f.conversation.context.mock.mockImplementation(async () => {
    started.resolve();
    return reading.promise;
  });
  const publication = f.commands.publish();
  const rejected = assert.rejects(publication, /History read failed/);
  await started.promise;
  const closing = f.commands.close();
  reading.reject(new Error("History read failed"));
  await Promise.all([rejected, closing]);
  assert.deepEqual(f.events, []);
});
