import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { mkdtemp, rm } from "node:fs/promises";
import { createConnection } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createInterface } from "node:readline";
import { test } from "node:test";
import { createBridge } from "../../scripts/runtime/termux/bridge.mjs";
import { snapshot } from "../../scripts/runtime/termux/snapshot.mjs";

const token = "a".repeat(64);
const sessionId = "12345678-1234-1234-1234-123456789abc";
const connect = { type: "connect", token, sessionId, project: null, apiKey: "test-key" };
const runtime = `
import { createInterface } from 'node:readline';
import { readFileSync, writeFileSync, existsSync } from 'node:fs';
const file = process.argv[1];
let messages = existsSync(file) ? JSON.parse(readFileSync(file, 'utf8')) : [];
let isStreaming = false;
const send = event => process.stdout.write(JSON.stringify(event) + '\\n');
const state = () => ({messages, isStreaming, thinkingLevel:'off', activity:isStreaming?'working':'idle'});
const publish = () => send({type:'snapshot',data:state()});
createInterface({input:process.stdin}).on('line', line => {
  const command = JSON.parse(line);
  if (command.type === 'initialize') {
    send({type:'ready'});
    publish();
  } else if (command.type === 'prompt') {
    messages.push({role:'user',content:command.message});
    isStreaming = true;
    send({id:command.id,type:'response',command:'prompt',success:true,data:{disposition:'accepted',isStreaming:true}});
    publish();
    setTimeout(() => {
      messages.push({role:'assistant',content:'completed'});
      isStreaming = false;
      writeFileSync(file, JSON.stringify(messages));
      publish();
    }, 100);
  } else send({id:command.id,type:'response',command:command.type,success:true,data:state()});
});
`;

async function fixture(t, overrides = {}) {
  const dataRoot = await mkdtemp(join(tmpdir(), "mybot-bridge-"));
  const options = {
    token, dataRoot, source: "test-source", port: 0,
    spawnWorker: ({ sessionDir }) => spawn(process.execPath, ["--input-type=module", "-e", runtime, join(sessionDir, "messages.json")], { stdio: ["pipe", "pipe", "pipe"] }),
    ...overrides,
  };
  let bridge = await createBridge(options);
  t.after(async () => { await bridge.close(); await rm(dataRoot, { recursive: true, force: true }); });
  return {
    get port() { return bridge.server.address().port; },
    async restart() { await bridge.close(); bridge = await createBridge(options); },
  };
}

async function client(port) {
  const socket = createConnection({ host: "127.0.0.1", port });
  await new Promise((accept, reject) => { socket.once("connect", accept); socket.once("error", reject); });
  const pending = [];
  const events = [];
  createInterface({ input: socket }).on("line", line => {
    events.push(JSON.parse(line));
    pending.shift()?.();
  });
  return {
    socket,
    send(event) { socket.write(JSON.stringify(event) + "\n"); },
    async next(predicate = () => true) {
      const timeout = setTimeout(() => { socket.destroy(new Error("Event timeout")); }, 5000);
      try {
        for (;;) {
          while (events.length) {
            const event = events.shift();
            if (predicate(event)) return event;
          }
          await new Promise(accept => pending.push(accept));
        }
      } finally { clearTimeout(timeout); }
    },
  };
}

test("rejects authentication and unsafe connection locations", async t => {
  const bridge = await fixture(t);
  for (const request of [
    { ...connect, token: "b".repeat(64) },
    { ...connect, sessionId: "../other" },
    { ...connect, project: "../other" },
    { ...connect, project: "/tmp" },
    { ...connect, apiKey: "" },
  ]) {
    const peer = await client(bridge.port);
    peer.send(request);
    const response = await peer.next();
    assert.equal(response.success, false);
    assert.equal(response.command, "connect");
    assert.equal(JSON.stringify(response).includes("test-key"), false);
    peer.socket.destroy();
  }
});

test("prompt admission, reconnect, and bridge restart preserve completed messages", async t => {
  const bridge = await fixture(t);
  const first = await client(bridge.port);
  first.send(connect);
  assert.equal((await first.next(event => event.command === "connect")).success, true);
  first.send({ id: 1, type: "prompt", message: "hello" });
  const admitted = await first.next(event => event.command === "prompt");
  assert.equal(admitted.data.disposition, "accepted");
  assert.equal(admitted.data.isStreaming, true);
  const working = await first.next(event => event.type === "snapshot" && event.data.isStreaming);
  assert.deepEqual(working.data.messages, [{ role: "user", content: "hello" }]);
  first.socket.destroy();
  const second = await client(bridge.port);
  second.send(connect);
  await second.next(event => event.command === "connect");
  const done = await second.next(event => event.type === "snapshot" && !event.data.isStreaming);
  assert.equal(done.data.messages.at(-1).content, "completed");
  second.socket.destroy();
  await bridge.restart();
  const restored = await client(bridge.port);
  restored.send(connect);
  await restored.next(event => event.command === "connect");
  restored.send({ id: 2, type: "get_messages" });
  const history = await restored.next(event => event.command === "get_messages");
  assert.deepEqual(history.data.messages, done.data.messages);
  restored.socket.destroy();
});

test("snapshot replaces generation partials and tool progress with committed entries", () => {
  const user = { role: "user", content: "hello" };
  const partial = { role: "assistant", content: [{ type: "text", text: "par" }] };
  const conversation = { entries: [{ model: [user] }], docs: { "pi.live": { run: {}, generation: { message: partial } } } };
  const view = { conversation };
  assert.deepEqual(snapshot(view).data.messages, [user, partial]);
  const answer = { role: "assistant", content: [{ type: "toolCall", id: "call" }] };
  conversation.entries.push({ model: [answer] });
  conversation.docs["pi.live"] = { run: {}, tools: [{ callId: "call", status: "running", output: "working" }] };
  assert.equal(snapshot(view).data.messages.at(-1).content[0].text, "working");
  const result = { role: "toolResult", toolCallId: "call", content: "done" };
  conversation.entries.push({ model: [result] });
  conversation.docs["pi.live"] = {};
  assert.deepEqual(snapshot(view).data.messages, [user, answer, result]);
  assert.equal(snapshot(view).data.isStreaming, false);
});

test("queues startup commands and accepts a Unicode project folder", async t => {
  const bridge = await fixture(t);
  const peer = await client(bridge.port);
  peer.send({ ...connect, project: "My café" });
  peer.send({ id: 1, type: "get_state" });
  peer.send({ id: 2, type: "get_messages" });
  assert.equal((await peer.next(event => event.command === "connect")).success, true);
  assert.equal((await peer.next(event => event.command === "get_state")).success, true);
  assert.equal((await peer.next(event => event.command === "get_messages")).success, true);
  peer.socket.destroy();
});

test("worker crash reports startup failure without exposing credentials", async t => {
  const bridge = await fixture(t, {
    spawnWorker: () => spawn(process.execPath, ["-e", "process.exit(1)"], { stdio: ["pipe", "pipe", "pipe"] }),
  });
  const peer = await client(bridge.port);
  peer.send(connect);
  const event = await peer.next();
  assert.equal(event.command, "connect");
  assert.equal(event.success, false);
  assert.equal(JSON.stringify(event).includes(connect.apiKey), false);
  peer.socket.destroy();
});

test("snapshot reports pending inbox and retry activity", () => {
  const view = { conversation: { entries: [], docs: {
    "pi.inbox": { items: [{ id: "pending" }] },
    "pi.agent": { thinkingLevel: "high" },
    "pi.live": { generation: { attempt: 2, retry: { at: 1500 } } },
  } } };
  const event = snapshot(view, 1000);
  assert.equal(event.data.isStreaming, true);
  assert.equal(event.data.activity, "retrying");
  assert.equal(event.data.thinkingLevel, "high");
  assert.equal(event.attempt, 3);
  assert.equal(event.delayMs, 500);
});
