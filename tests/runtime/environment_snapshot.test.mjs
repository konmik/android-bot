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
  assert.deepEqual(event.data.messages, [committed, partial, { role: "toolResult", toolCallId: "tool", content: [{ type: "text", text: "partial stdout" }] }]);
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
  assert.deepEqual(event.data.messages, [tool]);
  assert.equal(event.data.isStreaming, false);
  assert.equal(event.data.thinkingLevel, "high");
});
