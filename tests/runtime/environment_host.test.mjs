import assert from "node:assert/strict";
import { test } from "node:test";
import { PassThrough } from "node:stream";
import { createInterface } from "node:readline";
import { createHost } from "../../scripts/runtime/environment/host.mjs";

const workerUrl = new URL("data:text/javascript," + encodeURIComponent(`
import { createInterface } from "node:readline";
const input = createInterface({ input: process.stdin });
let closing = false;
async function close() {
  if (closing) return;
  closing = true;
  await new Promise(resolve => setTimeout(resolve, 30));
  process.stdout.write(JSON.stringify({ type: "flushed" }) + "\\n");
  process.exit(0);
}
input.on("line", line => {
  const command = JSON.parse(line);
  if (command.type === "crash") throw new Error("isolated failure");
  if (command.type === "close") return void close();
  process.stdout.write(JSON.stringify({ type: command.type, cwd: command.cwd, message: command.message,
    directory: process.env.PI_CODING_AGENT_DIR, owner: process.env.PHONE_OWNER, policy: process.env.PHONE_DISPLAY_POLICY }) + "\\n");
});
input.on("close", () => void close());
`));

function setup(t) {
  const input = new PassThrough();
  const output = new PassThrough();
  const errors = new PassThrough();
  const events = [];
  const waiters = new Set();
  const host = createHost({ input, output, errors, workerUrl });
  createInterface({ input: output }).on("line", line => {
    events.push(JSON.parse(line));
    for (const check of waiters) check();
  });
  t.after(async () => {
    input.end();
    host.close();
    await host.finished;
  });
  return {
    host,
    input,
    events,
    send: command => input.write(JSON.stringify(command) + "\n"),
    until: predicate => new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        waiters.delete(check);
        reject(new Error("Missing expected host event. " + JSON.stringify(events)));
      }, 3000);
      const check = () => {
        const event = events.find(predicate);
        if (!event) return;
        clearTimeout(timer);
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

test("host routes commands and isolates session directories and device owners", async t => {
  const runtime = setup(t);
  runtime.send(opened(first, "/projects/first", "owner-a"));
  runtime.send(opened(second, "/projects/second", "owner-b"));
  const a = await runtime.until(event => event.sessionId === first && event.event.type === "initialize");
  const b = await runtime.until(event => event.sessionId === second && event.event.type === "initialize");
  assert.equal(a.event.cwd, "/projects/first");
  assert.equal(a.event.directory, `/sessions/${first}`);
  assert.equal(a.event.owner, "owner-a");
  assert.equal(b.event.cwd, "/projects/second");
  assert.equal(b.event.directory, `/sessions/${second}`);
  assert.equal(b.event.owner, "owner-b");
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
  const runtime = setup(t);
  runtime.send(opened(first, "/workspace", "a"));
  await runtime.until(event => event.event.type === "initialize");
  runtime.send({ type: "close", sessionId: first });
  runtime.send({ type: "close", sessionId: first });
  await runtime.until(event => event.event.type === "closed");
  assert.deepEqual(runtime.events.map(event => event.event.type), ["initialize", "flushed", "closed"]);
  runtime.send(opened(first, "/projects/reopened", "new-owner"));
  const reopened = await runtime.until(event => event.event.cwd === "/projects/reopened");
  assert.equal(reopened.event.owner, "new-owner");
});

test("host EOF gracefully closes all sessions before finishing", async t => {
  const runtime = setup(t);
  runtime.send(opened(first, "/workspace", "a"));
  runtime.send(opened(second, "/workspace", "b"));
  runtime.input.end();
  await runtime.host.finished;
  assert.equal(runtime.events.filter(event => event.event.type === "flushed").length, 2);
  assert.equal(runtime.events.filter(event => event.event.type === "closed").length, 2);
  assert.equal(runtime.events.filter(event => event.event.type === "fatal").length, 0);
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
