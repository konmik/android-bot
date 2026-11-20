import assert from "node:assert/strict";
import { test } from "node:test";
import { MessageIdentities, snapshot as nativeSnapshot } from "../../scripts/runtime/environment/snapshot.mjs";

const idleStatus = { activity: "idle", message: "" };
const snapshot = (view, now, history, status = idleStatus) => nativeSnapshot(view, status, now, history);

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
  } } }, 1000, {}, { activity: "retrying", message: "Retrying overflow compaction (attempt 2)...", reason: "overflow", attempt: 2, retryAt: 2500 });
  assert.equal(event.data.activity, "retrying");
  assert.equal(event.data.activityMessage, "Retrying overflow compaction (attempt 2)...");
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
    assert.deepEqual(event.data.completedAssistantMessage, {
      durableId: "entry:entry-199:0",
      messageId: previous.at(-1).id,
    });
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
  assert.equal(event.data.completedAssistantMessage, null);
  assert.equal(event.data.historyCursor, null);
  assert.equal(event.data.hasOlderMessages, false);
});

function streamingView(taskId = "response-task", attempt = 0) {
  const view = historyView(2);
  view.conversation.docs["pi.live"] = {
    run: { taskId },
    generation: { attempt, message: { role: "assistant", content: "partial", timestamp: 1000 } },
  };
  return view;
}

test("a published response keeps its ID when committed with its completed content", () => {
  const identities = new MessageIdentities();
  const view = streamingView();
  const streamed = snapshot(view, 0, { identities }).data.messages.at(-1);
  view.conversation.entries.push({ id: "response", byTaskId: "response-task", model: [{ role: "assistant", content: "complete response", timestamp: 1000 }] });
  delete view.conversation.docs["pi.live"];
  const completed = snapshot(view, 0, { identities }).data.messages.at(-1);
  assert.equal(completed.id, streamed.id);
  assert.equal(completed.content, "complete response");
  assert.equal(snapshot(view, 0, { identities }).data.messages.at(-1).id, streamed.id);
  assert.equal(snapshot(view).data.messages.at(-1).id, "entry:response:0");
});

test("live response IDs stay stable when unrelated entries append", () => {
  const identities = new MessageIdentities();
  const view = streamingView();
  const initial = snapshot(view, 0, { identities }).data.messages.at(-1).id;
  view.conversation.entries.push({ id: "tool-output", model: [{ role: "toolResult", content: "output" }] });
  const updated = snapshot(view, 0, { identities }).data.messages.at(-1).id;
  assert.equal(updated, initial);
});

test("a response keeps its ID if its live record clears before the commit is published", () => {
  const identities = new MessageIdentities();
  const view = streamingView();
  const initial = snapshot(view, 0, { identities }).data.messages.at(-1).id;
  delete view.conversation.docs["pi.live"];
  snapshot(view, 0, { identities });
  view.conversation.entries.push({ id: "response", byTaskId: "response-task", model: [{ role: "assistant", content: "complete" }] });
  assert.equal(snapshot(view, 0, { identities }).data.messages.at(-1).id, initial);
});

test("retry attempts keep separate IDs when responses commit under the same task", () => {
  const identities = new MessageIdentities();
  const view = streamingView();
  const firstId = snapshot(view, 0, { identities }).data.messages.at(-1).id;
  view.conversation.entries.push({ id: "attempt-zero", byTaskId: "response-task", model: [{ role: "assistant", content: "partial", timestamp: 1000 }] });
  view.conversation.docs["pi.live"].generation = { attempt: 1, message: { role: "assistant", content: "retry", timestamp: 2000 } };
  const retry = snapshot(view, 0, { identities }).data.messages;
  const retryId = retry.at(-1).id;
  assert.equal(retry.at(-2).id, firstId);
  assert.notEqual(retryId, firstId);
  view.conversation.entries.push({ id: "attempt-one", byTaskId: "response-task", model: [{ role: "assistant", content: "retry complete", timestamp: 2000 }] });
  delete view.conversation.docs["pi.live"];
  const completed = snapshot(view, 0, { identities }).data.messages;
  assert.equal(completed.at(-2).id, firstId);
  assert.equal(completed.at(-1).id, retryId);
});

test("tool handoffs with a new task have separate response IDs", () => {
  const identities = new MessageIdentities();
  const view = streamingView();
  const firstId = snapshot(view, 0, { identities }).data.messages.at(-1).id;
  view.conversation.entries.push({ id: "tool-call", byTaskId: "response-task", model: [{ role: "assistant", content: [{ type: "toolCall", id: "call" }], timestamp: 1000 }] });
  view.conversation.docs["pi.live"].run.taskId = "next-task";
  const next = snapshot(view, 0, { identities }).data.messages;
  assert.equal(next.at(-2).id, firstId);
  assert.notEqual(next.at(-1).id, firstId);
});

test("a new response under the same task and attempt remains visible after interruption", () => {
  const identities = new MessageIdentities();
  const view = streamingView();
  const firstId = snapshot(view, 0, { identities }).data.messages.at(-1).id;
  view.conversation.entries.push({ id: "interrupted", byTaskId: "response-task", model: [{ role: "assistant", content: "partial", timestamp: 1000 }] });
  view.conversation.docs["pi.live"].generation.message = { role: "assistant", content: "continued", timestamp: 2000 };
  const continued = snapshot(view, 0, { identities }).data.messages;
  const continuedId = continued.at(-1).id;
  assert.equal(continued.at(-2).id, firstId);
  assert.equal(continued.at(-1).content, "continued");
  assert.notEqual(continuedId, firstId);
  view.conversation.entries.push({ id: "unrelated", model: [{ role: "toolResult", content: "output" }] });
  assert.equal(snapshot(view, 0, { identities }).data.messages.at(-1).id, continuedId);
  view.conversation.entries.push({ id: "continued", byTaskId: "response-task", model: [{ role: "assistant", content: "continued response", timestamp: 2000 }] });
  delete view.conversation.docs["pi.live"];
  const completed = snapshot(view, 0, { identities }).data.messages;
  assert.equal(completed.at(-1).id, continuedId);
  assert.equal(new Set(completed.map(message => message.id)).size, completed.length);
});

test("an aborted partial without a task keeps its displayed response ID", () => {
  const identities = new MessageIdentities();
  const view = streamingView();
  const initial = snapshot(view, 0, { identities }).data.messages.at(-1).id;
  view.conversation.entries.push({ id: "aborted", model: [{ role: "assistant", content: "partial", timestamp: 1000, stopReason: "aborted" }] });
  delete view.conversation.docs["pi.live"];
  assert.equal(snapshot(view, 0, { identities }).data.messages.at(-1).id, initial);
});

test("a same-time unscoped message with different content is not the aborted response", () => {
  const identities = new MessageIdentities();
  const view = streamingView();
  const initial = snapshot(view, 0, { identities }).data.messages.at(-1).id;
  view.conversation.entries.push({ id: "other", model: [{ role: "assistant", content: "unrelated", timestamp: 1000 }] });
  delete view.conversation.docs["pi.live"];
  assert.notEqual(snapshot(view, 0, { identities }).data.messages.at(-1).id, initial);
});

test("ambiguous committed candidates never share the live response ID", () => {
  for (const scoped of [true, false]) {
    const identities = new MessageIdentities();
    const view = streamingView();
    const initial = snapshot(view, 0, { identities }).data.messages.at(-1).id;
    for (const id of ["first", "second"]) {
      view.conversation.entries.push({ id, ...(scoped ? { byTaskId: "response-task" } : {}), model: [{ role: "assistant", content: "partial", timestamp: 1000 }] });
    }
    delete view.conversation.docs["pi.live"];
    const messages = snapshot(view, 0, { identities }).data.messages;
    assert.equal(messages.some(message => message.id === initial), false);
    assert.equal(new Set(messages.map(message => message.id)).size, messages.length);
  }
});

test("timestamps distinguish newly committed retry candidates from the same task", () => {
  const identities = new MessageIdentities();
  const view = streamingView();
  const initial = snapshot(view, 0, { identities }).data.messages.at(-1).id;
  view.conversation.entries.push(
    { id: "first", byTaskId: "response-task", model: [{ role: "assistant", content: "first", timestamp: 1000 }] },
    { id: "second", byTaskId: "response-task", model: [{ role: "assistant", content: "second", timestamp: 2000 }] },
  );
  delete view.conversation.docs["pi.live"];
  const messages = snapshot(view, 0, { identities }).data.messages;
  assert.equal(messages.at(-2).id, initial);
  assert.notEqual(messages.at(-1).id, initial);
});

test("a generation still present after its commit is only displayed once", () => {
  const identities = new MessageIdentities();
  const view = streamingView();
  const initial = snapshot(view, 0, { identities }).data;
  const displayedId = initial.messages.at(-1).id;
  const completedId = "entry:response:0";
  assert.deepEqual(initial.completedAssistantMessage, {
    durableId: "entry:entry-1:0",
    messageId: initial.messages.at(-2).id,
  });
  view.conversation.entries.push({ id: "response", byTaskId: "response-task", model: [{ role: "assistant", content: "complete", timestamp: 1000 }] });
  for (let index = 0; index < 2; index++) {
    const { messages, completedAssistantMessage, isStreaming } = snapshot(view, 0, { identities }).data;
    assert.equal(messages.length, initial.messages.length);
    assert.equal(messages.at(-1).id, displayedId);
    assert.equal(messages.at(-1).content, "complete");
    assert.deepEqual(completedAssistantMessage, { durableId: completedId, messageId: displayedId });
    assert.equal(isStreaming, true);
  }
  delete view.conversation.docs["pi.live"];
  const reopened = snapshot(view, 0, { identities: new MessageIdentities() }).data;
  assert.notEqual(reopened.messages.at(-1).id, displayedId);
  assert.deepEqual(reopened.completedAssistantMessage, { durableId: completedId, messageId: reopened.messages.at(-1).id });
});

test("the completion marker skips durable messages without a full visible reply", () => {
  const view = historyView(2);
  const image = { type: "image", mimeType: "image/png", data: "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVQIHWP4z8DwHwAFgAI/ScLbtAAAAABJRU5ErkJggg==" };
  view.conversation.entries.push({ id: "image-reply", model: [{ role: "assistant", content: [image] }] });
  const laterMessages = [
    { role: "assistant", content: "aborted reply", stopReason: "aborted" },
    { role: "assistant", content: "failed reply", stopReason: "error" },
    { role: "assistant", content: "reported error", errorMessage: "Disconnected" },
    { role: "assistant", content: [{ type: "text", text: " " }, { type: "toolCall", id: "call" }] },
    { role: "assistant", content: [{ type: "image", mimeType: "image/png" }] },
    { role: "toolResult", content: "tool result" },
  ];
  view.conversation.entries.push({ id: "later", model: laterMessages });
  assert.equal(snapshot(view).data.completedAssistantMessage.durableId, "entry:image-reply:0");
  view.conversation.entries.push({ id: "text-reply", model: [{ role: "assistant", content: [{ type: "text", text: "final reply" }] }] });
  assert.equal(snapshot(view).data.completedAssistantMessage.durableId, "entry:text-reply:0");
});

test("paging and compaction retain active response IDs without aliasing removed entries", () => {
  const identities = new MessageIdentities();
  const view = streamingView();
  const initial = snapshot(view, 0, { identities }).data.messages.at(-1).id;
  view.conversation.entries.push({ id: "response", byTaskId: "response-task", model: [{ role: "assistant", content: "complete", timestamp: 1000 }] });
  delete view.conversation.docs["pi.live"];
  snapshot(view, 0, { identities });
  view.conversation.entries.push(...historyView(100).conversation.entries.map(entry => ({ ...entry, id: `later-${entry.id}` })));
  const recent = snapshot(view, 0, { identities });
  assert.equal(recent.data.messages.some(message => message.id === initial), false);
  const expanded = snapshot(view, 0, { identities, before: recent.data.historyCursor });
  const oldest = snapshot(view, 0, { identities, start: expanded.data.historyCursor, before: expanded.data.historyCursor });
  assert.equal(oldest.data.messages.find(message => message.content === "complete").id, initial);
  view.conversation.entries = view.conversation.entries.slice(2);
  assert.equal(snapshot(view, 0, { identities, limit: 200 }).data.messages[0].id, initial);
  const removed = view.conversation.entries.shift();
  snapshot(view, 0, { identities });
  view.conversation.entries.unshift(removed);
  assert.equal(snapshot(view, 0, { identities, limit: 200 }).data.messages[0].id, "entry:response:0");
});


test("native activity projection is preserved without inferring activity from tasks or queued messages", () => {
  const view = { conversation: { entries: [], docs: { "pi.inbox": { items: [{ content: "queued" }] } } }, tasks: { tasks: { unrelated: { conversationId: "other", background: true } } } };
  assert.equal(nativeSnapshot(view, idleStatus).data.activity, "idle");
  const status = { activity: "working", message: "Waiting for deferred response..." };
  assert.deepEqual(nativeSnapshot(view, status).data.activityMessage, status.message);
});
