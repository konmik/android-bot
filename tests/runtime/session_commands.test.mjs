import assert from "node:assert/strict";
import { mock, test } from "node:test";
import { ConversationCommands, workingStatus } from "../../scripts/runtime/environment/session.mjs";

function fixture(busy = true) {
  const settled = Promise.withResolvers();
  const context = {};
  const events = [];
  const view = { value: { entries: [], docs: {
    "pi.live": busy ? { run: "run" } : {}, "pi.agent": { model: { provider: "provider", modelId: "model" } },
  } } };
  const conversation = {
    submit: mock.fn(async () => ({ wait: mock.fn(() => settled.promise) })),
    abort: mock.fn(async () => { view.value.docs["pi.live"] = {}; }),
    reset: mock.fn(async () => { view.value.entries = []; }),
    configure: mock.fn(async () => {}),
  };
  const images = { prompt: mock.fn((text, images) => images?.length ? [{ type: "text", text }, ...images] : text), messages: mock.fn(messages => messages) };
  const runtime = { refresh: mock.fn(async () => {}), getModel: mock.fn(() => ({ input: ["text", "image"] })) };
  const commands = new ConversationCommands({ conversation, context, view }, images, runtime, event => events.push(event), error => events.push({ type: "fatal", error: error.message }));
  return { commands, conversation, context, images, runtime, events, view, settled };
}

test("steering uses public durable admission and acknowledges before the run finishes", async () => {
  const f = fixture();
  await f.commands.command({ id: "steer-1", type: "steer", message: "Use pnpm" });
  assert.deepEqual(f.conversation.submit.mock.calls[0].arguments, [{ type: "input", content: "Use pnpm", whenBusy: "steer" }, f.context]);
  assert.deepEqual(f.events[0], { id: "steer-1", type: "response", command: "steer", success: true, data: { disposition: "accepted" } });
  assert.equal(f.events.at(-1).data.isBusy, true);
  await f.commands.command({ id: "abort-1", type: "abort" });
  assert.equal(f.conversation.abort.mock.callCount(), 1);
  assert.equal(f.events.find(event => event.id === "abort-1").success, true);
  f.commands.close();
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
  f.commands.close();
  idle.commands.close();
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
  assert.equal(f.commands.snapshot().data.isBusy, true);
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
  assert.equal(f.events.at(-1).error, "Provider unavailable");
  assert.equal(f.events.at(-1).data.messages[0].content, "Earlier message");
});

test("closed command owners reject new input and ignore late settlement", async () => {
  const f = fixture();
  await f.commands.command({ id: "steer", type: "steer", message: "Continue" });
  f.commands.close();
  f.settled.resolve({ status: "unanswered", reason: "model_error", detail: "Late error" });
  await f.settled.promise;
  assert.equal(f.events.some(event => event.error === "Late error"), false);
  await f.commands.command({ id: "closed", type: "steer", message: "No" });
  assert.match(f.events.at(-1).error, /closed/);
});

test("public live documents produce only supported activity values", () => {
  assert.equal(workingStatus({}).activity, "idle");
  assert.equal(workingStatus({}, [{}]).activity, "working");
  assert.equal(workingStatus({ run: "run", tools: [{ callId: "tool" }] }).activity, "working");
  assert.equal(workingStatus({ compactions: [{ reason: "overflow" }] }).activity, "compacting");
  assert.equal(workingStatus({ generation: { retry: { at: 100 } } }).activity, "retrying");
});


test("publication failure after admission does not reject an already accepted input", async () => {
  const f = fixture();
  let reads = 0;
  f.images.messages.mock.mockImplementation(messages => {
    if (++reads > 1) throw new Error("Image publication failed");
    return messages;
  });
  await assert.rejects(f.commands.command({ id: "steer", type: "steer", message: "Accepted" }), /Image publication failed/);
  assert.equal(f.events.filter(event => event.type === "response").length, 1);
  assert.equal(f.events[0].success, true);
  f.commands.close();
});


test("stop returns idle native history without resetting the conversation", async () => {
  const f = fixture();
  f.view.value.entries.push({ id: "saved", model: [{ role: "user", content: "Saved history" }] });
  await f.commands.command({ id: "stop", type: "abort" });
  const reply = f.events.find(event => event.id === "stop");
  assert.equal(reply.success, true);
  assert.equal(reply.data.isBusy, false);
  assert.equal(reply.data.messages[0].content, "Saved history");
  assert.equal(f.conversation.reset.mock.callCount(), 0);
});

test("clear waits for abort and reset before acknowledging empty native history", async () => {
  const f = fixture();
  const resetting = Promise.withResolvers();
  const entered = Promise.withResolvers();
  f.view.value.entries.push({ id: "saved", model: [{ role: "user", content: "Saved history" }] });
  f.conversation.reset.mock.mockImplementation(async (...args) => {
    assert.deepEqual(args, [undefined, f.context]);
    assert.equal(f.conversation.abort.mock.callCount(), 1);
    entered.resolve();
    await resetting.promise;
    f.view.value.entries = [];
  });
  const clear = f.commands.command({ id: "clear", type: "clear" });
  await entered.promise;
  assert.equal(f.events.some(event => event.id === "clear"), false);
  assert.equal(f.commands.snapshot().data.messages[0].content, "Saved history");
  resetting.resolve();
  await clear;
  const reply = f.events.find(event => event.id === "clear");
  assert.equal(reply.success, true);
  assert.deepEqual(reply.data.messages, []);
  assert.equal(reply.data.historyCursor, null);
  assert.equal(reply.data.hasOlderMessages, false);
  assert.equal(reply.data.isBusy, false);
});

test("failed reset reports failure and preserves the current native history", async () => {
  const f = fixture(false);
  f.view.value.entries.push({ id: "saved", model: [{ role: "user", content: "Saved history" }] });
  f.conversation.reset.mock.mockImplementation(async () => { throw new Error("Reset rejected"); });
  await f.commands.command({ id: "clear", type: "clear" });
  assert.equal(f.events.find(event => event.id === "clear").success, false);
  assert.equal(f.commands.snapshot().data.messages[0].content, "Saved history");
});
