import assert from "node:assert/strict";
import { test } from "node:test";
import { PassThrough } from "node:stream";
import { createInterface } from "node:readline";
import { createHost } from "../../scripts/runtime/environment/host.mjs";

function setup(t, { holdClose = false, openSession } = {}) {
  const input = new PassThrough();
  const output = new PassThrough();
  const events = [];
  const waiters = new Set();
  let holding = holdClose;
  const closeGates = [];
  const closeCalls = [];
  const releaseClose = () => {
    holding = false;
    for (const gate of closeGates.splice(0)) gate.resolve();
  };
  const defaultOpen = ({ sessionId, cwd, deviceOwner, displayPolicy, settings, send, fail }) => {
    const meta = {
      cwd,
      directory: `/sessions/${sessionId}`,
      owner: deviceOwner,
      policy: displayPolicy,
      settings,
    };
    let closed = false;
    send({ type: settings ? "settings-initialized" : "initialize", ...meta });
    return {
      command(command) {
        if (command.type === "crash") throw new Error("isolated failure");
        if (command.type === "async-crash") return Promise.reject(new Error("async isolated failure"));
        if (command.type === "fatal") return fail("reported failure");
        send({ type: command.type, message: command.message, ...meta });
      },
      async close() {
        closeCalls.push(sessionId);
        if (closed) return;
        closed = true;
        if (holding) {
          send({ type: "closing" });
          const gate = Promise.withResolvers();
          closeGates.push(gate);
          await gate.promise;
        }
        send({ type: "flushed" });
      },
    };
  };
  const host = createHost({ input, output, openSession: openSession ?? defaultOpen });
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
    closeCalls,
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

test("rejected opens acknowledge that no session owns the conversation", async t => {
  const runtime = setup(t);
  runtime.send({ ...opened(first, "/workspace", "owner"), displayPolicy: "invalid" });
  await runtime.until(value => value.sessionId === first && value.event.type === "closed");
  assert.deepEqual(runtime.events.map(value => value.event.type), ["fatal", "closed"]);
});

test("session construction failure releases the rejected conversation", async t => {
  const runtime = setup(t, { openSession: () => { throw new Error("construction failed"); } });
  runtime.send({ ...opened(first, "/workspace", "owner"), settings: true });
  await runtime.until(value => value.sessionId === first && value.event.type === "closed");
  assert.deepEqual(runtime.events.map(value => value.event.type), ["fatal", "closed"]);
  assert.match(runtime.events[0].event.error, /construction failed/);
});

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

test("a session failure closes only that session and leaves others running", async t => {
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

test("an async command failure closes its session without failing others", async t => {
  const runtime = setup(t);
  runtime.send(opened(first, "/workspace", "a"));
  runtime.send(opened(second, "/workspace", "b"));
  runtime.send({ type: "command", sessionId: first, command: { type: "async-crash" } });
  const failure = await runtime.until(event => event.sessionId === first && event.event.type === "fatal");
  assert.match(failure.event.error, /async isolated failure/);
  await runtime.until(event => event.sessionId === first && event.event.type === "closed");
  runtime.send({ type: "command", sessionId: second, command: { type: "prompt", message: "still running" } });
  const response = await runtime.until(event => event.event.message === "still running");
  assert.equal(response.sessionId, second);
});

test("closing waits for session flushing, is idempotent, and permits reopening afterward", async t => {
  const runtime = setup(t, { holdClose: true });
  runtime.send(opened(first, "/workspace", "a"));
  await runtime.until(event => event.event.type === "initialize");
  runtime.send({ type: "close", sessionId: first });
  runtime.send({ type: "close", sessionId: first });
  await runtime.until(event => event.event.type === "closing");
  assert.equal(runtime.events.some(event => event.event.type === "closed"), false);
  runtime.releaseClose();
  await runtime.until(event => event.event.type === "closed");
  assert.deepEqual(runtime.closeCalls, [first]);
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

test("closing rejects commands and duplicate opens until close completes", async t => {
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

test("fatal session failure closes once without emitting a second fatal error", async t => {
  const runtime = setup(t);
  runtime.send(opened(first, "/workspace", "a"));
  runtime.send({ type: "command", sessionId: first, command: { type: "fatal" } });
  await runtime.until(event => event.event.type === "closed");
  assert.equal(runtime.events.filter(event => event.event.type === "fatal").length, 1);
  assert.equal(runtime.events.find(event => event.event.type === "fatal").event.error, "reported failure");
});

test("session display policy is isolated and immutable across commands", async t => {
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

test("settings and conversation sessions share one host process", async t => {
  const runtime = setup(t);
  runtime.send({ ...opened(first, "/workspace", "settings"), settings: true });
  runtime.send(opened(second, "/projects/bot", "chat"));
  const settings = await runtime.until(event => event.sessionId === first && event.event.type === "settings-initialized");
  const chat = await runtime.until(event => event.sessionId === second && event.event.type === "initialize");
  assert.equal(settings.event.cwd, "/workspace");
  assert.equal(settings.event.settings, true);
  assert.equal(chat.event.cwd, "/projects/bot");
  assert.equal(chat.event.owner, "chat");
  assert.equal(chat.event.settings, false);
});
