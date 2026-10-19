import assert from "node:assert/strict";
import { test } from "node:test";
import { snapshot } from "../../scripts/runtime/environment/snapshot.mjs";

test("reconnection includes committed messages, a partial response and running tool output", () => {
  const committed = { role: "user", content: "hello" };
  const partial = { role: "assistant", content: [{ type: "text", text: "working" }] };
  const event = snapshot({ conversation: {
    entries: [{ model: [committed] }], docs: {
      "pi.live": { run: "run", generation: { message: partial }, tools: [{ callId: "tool", output: "partial stdout" }] },
    },
  } });
  assert.deepEqual(event.data.messages.map(({ id, ...message }) => message), [committed, partial, { role: "toolResult", toolCallId: "tool", content: [{ type: "text", text: "partial stdout" }] }]);
  assert.equal(new Set(event.data.messages.map(message => message.id)).size, 3);
  assert.equal(event.data.isStreaming, true);
});

test("retry status retains its reason, attempt and remaining delay", () => {
  const event = snapshot({ conversation: { entries: [], docs: {
    "pi.live": { run: "run", compactions: [{ reason: "overflow", attempt: 1, retry: { at: 2500 } }] },
  } } }, 1000);
  assert.equal(event.data.activity, "retrying");
  assert.equal(event.reason, "overflow");
  assert.equal(event.attempt, 2);
  assert.equal(event.delayMs, 1500);
});

test("committed tool output is not duplicated when the session becomes idle", () => {
  const tool = { role: "toolResult", content: "done" };
  const event = snapshot({ conversation: { entries: [{ model: [tool] }], docs: {
    "pi.live": { tools: [{ entry: "committed", output: "done" }] }, "pi.agent": { thinkingLevel: "high" },
  } } });
  assert.deepEqual(event.data.messages.map(({ id, ...message }) => message), [tool]);
  assert.equal(event.data.isStreaming, false);
  assert.equal(event.data.thinkingLevel, "high");
});

function historyView(count) {
  return { conversation: {
    entries: Array.from({ length: count }, (_, index) => ({
      id: `entry-${index}`,
      model: [{ role: index % 2 === 0 ? "user" : "assistant", content: `message ${index}` }],
    })),
    docs: {},
  } };
}

test("initial history contains the latest fifty messages", () => {
  const event = snapshot(historyView(200));
  assert.equal(event.data.messages.length, 50);
  assert.equal(event.data.messages[0].content, "message 150");
  assert.equal(event.data.messages.at(-1).content, "message 199");
  assert.equal(event.data.historyCursor, event.data.messages[0].id);
  assert.equal(event.data.hasOlderMessages, true);
});

test("loading older windows preserves message order without gaps or duplicates", () => {
  const view = historyView(200);
  let event = snapshot(view);
  for (const oldest of [100, 50, 0]) {
    const previous = event.data.messages;
    event = snapshot(view, 0, { start: event.data.historyCursor, before: event.data.historyCursor });
    assert.deepEqual(event.data.messages.map(message => message.content), Array.from({ length: 200 - oldest }, (_, index) => `message ${oldest + index}`));
    assert.deepEqual(event.data.messages.slice(-previous.length), previous);
    assert.equal(new Set(event.data.messages.map(message => message.id)).size, event.data.messages.length);
  }
  assert.equal(event.data.hasOlderMessages, false);
});

test("loaded history survives new committed messages and partial response updates", () => {
  const view = historyView(200);
  const initial = snapshot(view);
  const expanded = snapshot(view, 0, { start: initial.data.historyCursor, before: initial.data.historyCursor });
  view.conversation.entries.push({ id: "new-user", model: [{ role: "user", content: "new question" }] });
  view.conversation.docs["pi.live"] = { run: { taskId: "run-task" }, generation: { attempt: 0, message: { role: "assistant", content: "partial" } } };
  const partial = snapshot(view, 0, { start: expanded.data.historyCursor });
  assert.deepEqual(partial.data.messages.slice(0, expanded.data.messages.length), expanded.data.messages);
  assert.equal(partial.data.historyCursor, expanded.data.historyCursor);
  const partialId = partial.data.messages.at(-1).id;
  view.conversation.docs["pi.live"].generation.message.content = "partial response";
  const updated = snapshot(view, 0, { start: partial.data.historyCursor });
  assert.equal(updated.data.messages.at(-1).id, partialId);
  assert.equal(updated.data.messages.at(-1).content, "partial response");
  view.conversation.entries.push({ id: "new-response", model: [{ role: "assistant", content: "complete" }] });
  delete view.conversation.docs["pi.live"];
  const complete = snapshot(view, 0, { start: updated.data.historyCursor });
  assert.equal(complete.data.historyCursor, expanded.data.historyCursor);
  assert.equal(complete.data.messages.length, 102);
  assert.equal(complete.data.messages.at(-1).content, "complete");
});

test("missing retained cursor resets compacted history to the latest window", () => {
  const view = historyView(200);
  const initial = snapshot(view);
  const expanded = snapshot(view, 0, { before: initial.data.historyCursor });
  view.conversation.entries = view.conversation.entries.slice(120);
  const compacted = snapshot(view, 0, { start: expanded.data.historyCursor });
  assert.equal(compacted.data.messages.length, 50);
  assert.equal(compacted.data.messages[0].content, "message 150");
  assert.equal(compacted.data.hasOlderMessages, true);
});

test("page boundaries include the whole user turn and its tool results", () => {
  const view = historyView(100);
  view.conversation.entries.splice(46, 6, ...[
    { role: "user", content: "run tools" },
    { role: "assistant", content: [{ type: "toolCall", id: "first" }] },
    { role: "toolResult", toolCallId: "first", content: "first output" },
    { role: "assistant", content: [{ type: "toolCall", id: "second" }] },
    { role: "toolResult", toolCallId: "second", content: "second output" },
    { role: "assistant", content: "done" },
  ].map((message, index) => ({ id: `tool-entry-${index}`, model: [message] })));
  const event = snapshot(view);
  assert.equal(event.data.messages[0].content, "run tools");
  assert.equal(event.data.messages.length, 54);
  assert.deepEqual(event.data.messages.slice(0, 6).map(message => message.role), ["user", "assistant", "toolResult", "assistant", "toolResult", "assistant"]);
});

test("stable IDs survive entry removal and distinguish models within one entry", () => {
  const view = historyView(4);
  view.conversation.entries[2].model.push({ role: "assistant", content: "second model" });
  const initial = snapshot(view);
  view.conversation.entries.shift();
  const updated = snapshot(view);
  assert.deepEqual(updated.data.messages, initial.data.messages.slice(1));
  assert.equal(new Set(updated.data.messages.map(message => message.id)).size, updated.data.messages.length);
});

test("a transcript without a user boundary keeps its complete tool group", () => {
  const messages = [{ role: "assistant", content: [{ type: "toolCall", id: "first" }] }];
  for (let index = 0; index < 60; index++) {
    messages.push({ role: "toolResult", toolCallId: `tool-${index}`, content: "output" });
  }
  const view = { conversation: { entries: messages.map((message, index) => ({ id: `entry-${index}`, model: [message] })), docs: {} } };
  const event = snapshot(view);
  assert.equal(event.data.messages.length, messages.length);
  assert.equal(event.data.messages[0].role, "assistant");
  assert.equal(event.data.hasOlderMessages, false);
});

test("empty history has no cursor or older messages", () => {
  const event = snapshot(historyView(0));
  assert.deepEqual(event.data.messages, []);
  assert.equal(event.data.historyCursor, null);
  assert.equal(event.data.hasOlderMessages, false);
});
