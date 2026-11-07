import assert from "node:assert/strict";
import { test } from "node:test";
import { PassThrough } from "node:stream";
import { createInterface } from "node:readline";
import { createHost } from "../../scripts/runtime/environment/host.mjs";

const workerUrl = new URL("data:text/javascript," + encodeURIComponent(`
import { createInterface } from "node:readline";
import { workerData } from "node:worker_threads";
const closeGate = new Int32Array(workerData.closeGate);
const input = createInterface({ input: process.stdin });
let closing = false;
async function close() {
  if (closing) return;
  closing = true;
  if (Atomics.load(closeGate, 0) === 0) {
    process.stdout.write(JSON.stringify({ type: "closing" }) + "\\n");
    Atomics.wait(closeGate, 0, 0);
  }
  await new Promise(resolve => process.stdout.write(JSON.stringify({ type: "flushed" }) + "\\n", resolve));
  process.exit(0);
}
input.on("line", line => {
  const command = JSON.parse(line);
  if (command.type === "crash") throw new Error("isolated failure");
  if (command.type === "malformed") return process.stdout.write("{\\n");
  if (command.type === "fatal") return process.stdout.write(JSON.stringify({ type: "fatal", error: "reported failure" }) + "\\n");
  if (command.type === "close") return void close();
  process.stdout.write(JSON.stringify({ type: command.type, cwd: command.cwd, message: command.message,
    directory: process.env.PI_CODING_AGENT_DIR, owner: process.env.PHONE_OWNER, appName: process.env.APP_NAME, policy: process.env.PHONE_DISPLAY_POLICY }) + "\\n");
});
input.on("close", () => void close());
`));

function setup(t, { holdClose = false, settingsWorkerUrl = workerUrl } = {}) {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const input = new PassThrough();
  const output = new PassThrough();
  const errors = new PassThrough();
  const events = [];
  const waiters = new Set();
  const closeGate = new Int32Array(new SharedArrayBuffer(4));
  Atomics.store(closeGate, 0, holdClose ? 0 : 1);
  const releaseClose = () => {
    Atomics.store(closeGate, 0, 1);
    Atomics.notify(closeGate, 0);
  };
  const host = createHost({ input, output, errors, workerUrl, settingsWorkerUrl, workerOptions: { workerData: { closeGate: closeGate.buffer } } });
  createInterface({ input: output }).on("line", line => {
    events.push(JSON.parse(line));
    for (const check of waiters) check();
  });
  t.after(async () => {
    releaseClose();
    input.end();
    host.close();
    await host.finished;
  });
  return {
    host,
    input,
    events,
    releaseClose,
    send: command => input.write(JSON.stringify(command) + "\n"),
    until: predicate => new Promise(resolve => {
      const check = () => {
        const event = events.find(predicate);
        if (!event) return;
        waiters.delete(check);
        resolve(event);
      };
      waiters.add(check);
      check();
    }),
  };
}

const first = "11111111-1111-4111-8111-111111111111";
const second = "22222222-2222-4222-8222-222222222222";
const opened = (sessionId, cwd, deviceOwner) => ({ type: "open", sessionId, cwd, deviceOwner, displayPolicy: "PhysicalAllowed" });

test("rejected opens acknowledge that no worker owns the conversation", async t => {
  const runtime = setup(t);
  runtime.send({ ...opened(first, "/workspace", "owner"), displayPolicy: "invalid" });
  await runtime.until(value => value.sessionId === first && value.event.type === "closed");
  assert.deepEqual(runtime.events.map(value => value.event.type), ["fatal", "closed"]);
});

test("worker construction failure releases the rejected conversation", async t => {
  const runtime = setup(t, { settingsWorkerUrl: "invalid-worker-path" });
  runtime.send({ ...opened(first, "/workspace", "owner"), settings: true });
  await runtime.until(value => value.sessionId === first && value.event.type === "closed");
  assert.deepEqual(runtime.events.map(value => value.event.type), ["fatal", "closed"]);
});

test("host routes commands and isolates session directories and device owners", async t => {
  const previousName = process.env.APP_NAME;
  process.env.APP_NAME = "Configured app name";
  t.after(() => {
    if (previousName === undefined) delete process.env.APP_NAME;
    else process.env.APP_NAME = previousName;
  });
  const runtime = setup(t);
  runtime.send(opened(first, "/projects/first", "owner-a"));
  runtime.send(opened(second, "/projects/second", "owner-b"));
  const a = await runtime.until(event => event.sessionId === first && event.event.type === "initialize");
  const b = await runtime.until(event => event.sessionId === second && event.event.type === "initialize");
  assert.equal(a.event.cwd, "/projects/first");
  assert.equal(a.event.directory, `/sessions/${first}`);
  assert.equal(a.event.owner, "owner-a");
  assert.equal(a.event.appName, process.env.APP_NAME);
  assert.equal(b.event.cwd, "/projects/second");
  assert.equal(b.event.directory, `/sessions/${second}`);
  assert.equal(b.event.owner, "owner-b");
  assert.equal(b.event.appName, process.env.APP_NAME);
  runtime.send({ type: "command", sessionId: second, command: { type: "prompt", message: "second only" } });
  const response = await runtime.until(event => event.event.type === "prompt");
  assert.equal(response.sessionId, second);
  assert.equal(response.event.message, "second only");
});

test("a worker failure leaves the other session running", async t => {
  const runtime = setup(t);
  runtime.send(opened(first, "/workspace", "a"));
  runtime.send(opened(second, "/workspace", "b"));
  runtime.send({ type: "command", sessionId: first, command: { type: "crash" } });
  const failure = await runtime.until(event => event.sessionId === first && event.event.type === "fatal");
  assert.match(failure.event.error, /isolated failure/);
  await runtime.until(event => event.sessionId === first && event.event.type === "closed");
  runtime.send({ type: "command", sessionId: second, command: { type: "prompt", message: "still alive" } });
  const response = await runtime.until(event => event.event.message === "still alive");
  assert.equal(response.sessionId, second);
});

test("closing waits for worker flushing and permits reopening after worker exit", async t => {
  const runtime = setup(t, { holdClose: true });
  runtime.send(opened(first, "/workspace", "a"));
  await runtime.until(event => event.event.type === "initialize");
  runtime.send({ type: "close", sessionId: first });
  runtime.send({ type: "close", sessionId: first });
  await runtime.until(event => event.event.type === "closing");
  assert.equal(runtime.events.some(event => event.event.type === "closed"), false);
  runtime.releaseClose();
  await runtime.until(event => event.event.type === "closed");
  assert.deepEqual(runtime.events.map(event => event.event.type), ["initialize", "closing", "flushed", "closed"]);
  runtime.send(opened(first, "/projects/reopened", "new-owner"));
  const reopened = await runtime.until(event => event.event.cwd === "/projects/reopened");
  assert.equal(reopened.event.owner, "new-owner");
});

test("host EOF gracefully closes all sessions before finishing", async t => {
  const runtime = setup(t, { holdClose: true });
  runtime.send(opened(first, "/workspace", "a"));
  runtime.send(opened(second, "/workspace", "b"));
  let finished = false;
  runtime.host.finished.then(() => { finished = true; });
  runtime.input.end();
  await runtime.until(event => event.sessionId === first && event.event.type === "closing");
  await runtime.until(event => event.sessionId === second && event.event.type === "closing");
  assert.equal(finished, false);
  assert.equal(runtime.events.some(event => event.event.type === "closed"), false);
  runtime.releaseClose();
  await runtime.host.finished;
  assert.equal(runtime.events.filter(event => event.event.type === "flushed").length, 2);
  assert.equal(runtime.events.filter(event => event.event.type === "closed").length, 2);
  assert.equal(runtime.events.filter(event => event.event.type === "fatal").length, 0);
});

test("closing rejects commands and duplicate opens until worker exit", async t => {
  const runtime = setup(t, { holdClose: true });
  runtime.send(opened(first, "/workspace", "a"));
  await runtime.until(event => event.event.type === "initialize");
  runtime.send({ type: "close", sessionId: first });
  await runtime.until(event => event.event.type === "closing");
  runtime.send({ type: "command", sessionId: first, command: { type: "prompt", message: "rejected" } });
  await runtime.until(event => event.event.error === "The session is closed.");
  runtime.send(opened(first, "/replacement", "b"));
  await runtime.until(event => event.event.error === "Invalid or duplicate session ID.");
  assert.equal(runtime.events.some(event => event.event.message === "rejected"), false);
  assert.equal(runtime.events.some(event => event.event.type === "closed"), false);
});

test("fatal worker output preserves admission and suppresses a second exit failure", async t => {
  const runtime = setup(t);
  runtime.send(opened(first, "/workspace", "a"));
  runtime.send({ type: "command", sessionId: first, command: { type: "fatal" } });
  await runtime.until(event => event.event.error === "reported failure");
  runtime.send({ type: "command", sessionId: first, command: { type: "prompt", message: "still admitted" } });
  await runtime.until(event => event.event.message === "still admitted");
  runtime.send({ type: "command", sessionId: first, command: { type: "close" } });
  await runtime.until(event => event.event.type === "closed");
  assert.equal(runtime.events.filter(event => event.event.type === "fatal").length, 1);
});

test("malformed output closes the worker while preserving final output", async t => {
  const runtime = setup(t, { holdClose: true });
  runtime.send(opened(first, "/workspace", "a"));
  runtime.send({ type: "command", sessionId: first, command: { type: "malformed" } });
  await runtime.until(event => event.event.type === "closing");
  assert.equal(runtime.events.find(event => event.event.type === "fatal").event.error, "Invalid runtime worker response.");
  assert.equal(runtime.events.some(event => event.event.type === "closed"), false);
  runtime.releaseClose();
  await runtime.until(event => event.event.type === "closed");
  assert.deepEqual(runtime.events.map(event => event.event.type), ["initialize", "fatal", "closing", "flushed", "closed"]);
});

test("close timeout terminates a worker before its conversation can reopen", async t => {
  const runtime = setup(t, { holdClose: true });
  runtime.send(opened(first, "/workspace", "a"));
  runtime.send({ type: "close", sessionId: first });
  await runtime.until(event => event.event.type === "closing");
  t.mock.timers.tick(5000);
  await runtime.until(event => event.event.type === "closed");
  assert.equal(runtime.events.some(event => event.event.type === "flushed"), false);
  assert.equal(runtime.events.some(event => event.event.type === "fatal"), false);
  runtime.send(opened(first, "/replacement", "b"));
  await runtime.until(event => event.event.cwd === "/replacement");
});


test("worker display policy is isolated and immutable across commands", async t => {
  const runtime = setup(t);
  runtime.send({ ...opened(first, "/projects/bot", "owner-a"), displayPolicy: "VirtualOnly" });
  runtime.send(opened(second, "/workspace", "owner-b"));
  assert.equal((await runtime.until(event => event.sessionId === first && event.event.type === "initialize")).event.policy, "VirtualOnly");
  assert.equal((await runtime.until(event => event.sessionId === second && event.event.type === "initialize")).event.policy, "PhysicalAllowed");
  runtime.send({ type: "command", sessionId: first, displayPolicy: "PhysicalAllowed", command: { type: "prompt", displayPolicy: "PhysicalAllowed" } });
  assert.equal((await runtime.until(event => event.sessionId === first && event.event.type === "prompt")).event.policy, "VirtualOnly");
});

test("host rejects opens without an explicit valid display policy", async t => {
  const runtime = setup(t);
  runtime.send({ ...opened(first, "/workspace", "owner-a"), displayPolicy: "unknown" });
  const failure = await runtime.until(event => event.event.type === "fatal");
  assert.match(failure.event.error, /display policy/);
  assert.ok(!runtime.events.some(event => event.event.type === "initialize"));
});

test("settings requests use their dedicated entry while conversations keep their worker", async t => {
  const settingsWorkerUrl = new URL("data:text/javascript," + encodeURIComponent(`
import { createInterface } from "node:readline";
const input = createInterface({ input: process.stdin });
input.on("line", line => {
  const command = JSON.parse(line);
  if (command.type === "close") return process.exit(0);
  process.stdout.write(JSON.stringify({ type: "settings-initialized", cwd: command.cwd }) + "\\n");
});
input.on("close", () => process.exit(0));
`));
  const runtime = setup(t, { settingsWorkerUrl });
  runtime.send({ ...opened(first, "/workspace", "settings"), settings: true });
  runtime.send(opened(second, "/projects/bot", "chat"));
  const settings = await runtime.until(event => event.sessionId === first && event.event.type === "settings-initialized");
  const chat = await runtime.until(event => event.sessionId === second && event.event.type === "initialize");
  assert.equal(settings.event.cwd, "/workspace");
  assert.equal(chat.event.cwd, "/projects/bot");
  assert.equal(chat.event.owner, "chat");
});
