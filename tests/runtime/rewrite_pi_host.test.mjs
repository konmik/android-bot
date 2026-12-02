import assert from "node:assert/strict";
import { once } from "node:events";
import { createInterface } from "node:readline";
import { test } from "node:test";
import { Worker } from "node:worker_threads";

const workerUrl = new URL("data:text/javascript," + encodeURIComponent(`
import { registerHooks } from "node:module";
import { mock } from "node:test";
import { parentPort, workerData } from "node:worker_threads";

async function run() {
  let prompt;
  let abort;
  let nextSnapshotError;
  const sessions = [];

  function createSession() {
    const unsubscribe = mock.fn();
    const record = { listener: undefined, unsubscribe, session: undefined };
    const session = {
      sessionId: "session-" + (sessions.length + 1),
      isIdle: true,
      messages: [],
      agent: { state: {} },
      sessionManager: {
        getSessionName: mock.fn(() => {
          if (nextSnapshotError !== undefined) {
            const message = nextSnapshotError;
            nextSnapshotError = undefined;
            throw new Error(message);
          }
        }),
      },
      subscribe: mock.fn(listener => {
        record.listener = listener;
        return unsubscribe;
      }),
      prompt: mock.fn(() => {
        prompt = Promise.withResolvers();
        parentPort.postMessage("prompt started");
        return prompt.promise;
      }),
      abort: mock.fn(() => {
        abort = Promise.withResolvers();
        return abort.promise;
      }),
      dispose: mock.fn(),
    };
    record.session = session;
    sessions.push(record);
    return { session };
  }

  const mockUrl = "data:text/javascript,";
  const hooks = registerHooks({
    resolve(specifier, context, nextResolve) {
      if (specifier === "@earendil-works/pi-coding-agent") return { url: mockUrl, shortCircuit: true };
      return nextResolve(specifier, context);
    },
  });
  mock.module(mockUrl, { exports: {
    createAgentSessionServices: mock.fn(),
    createAgentSessionFromServices: mock.fn(createSession),
    SessionManager: { list: mock.fn(() => []), create: mock.fn() },
    SettingsManager: { inMemory: mock.fn() },
  } });
  parentPort.on("message", ({ operation, error, index, event }) => {
    if (operation === "snapshot") {
      nextSnapshotError = error;
      parentPort.postMessage(operation);
    } else if (operation === "emit") {
      sessions.at(index ?? -1)?.listener?.(event);
      parentPort.postMessage(operation);
    } else if (operation === "stats") {
      parentPort.postMessage(sessions.map(item => ({
        sessionId: item.session.sessionId,
        unsubscribeCalls: item.unsubscribe.mock.callCount(),
        disposeCalls: item.session.dispose.mock.callCount(),
      })));
    } else {
      const pending = operation === "prompt" ? prompt : abort;
      if (error === undefined) pending.resolve();
      else pending.reject(new Error(error));
      parentPort.postMessage(operation);
    }
  });
  await import(workerData);
  hooks.deregister();
  parentPort.close();
}

await run();
`));

function startHost(t) {
  const worker = new Worker(workerUrl, {
    execArgv: ["--experimental-test-module-mocks"],
    stdin: true,
    stdout: true,
    workerData: new URL("../../rewrite/src/main/runtime/pi-host.mjs", import.meta.url).href,
  });
  const frames = createInterface({ input: worker.stdout })[Symbol.asyncIterator]();
  t.after(() => worker.terminate());
  return {
    worker,
    send: command => worker.stdin.write(JSON.stringify(command) + "\n"),
    read: async () => {
      const { value, done } = await frames.next();
      assert.equal(done, false);
      return JSON.parse(value);
    },
    signal: async (operation, error) => {
      const received = once(worker, "message");
      worker.postMessage({ operation, error });
      assert.deepEqual(await received, [operation]);
    },
    emit: async (index, event) => {
      const received = once(worker, "message");
      worker.postMessage({ operation: "emit", index, event });
      assert.deepEqual(await received, ["emit"]);
    },
    stats: async () => {
      const received = once(worker, "message");
      worker.postMessage({ operation: "stats" });
      return (await received)[0];
    },
  };
}

test("rewrite Pi host acknowledges a prompt while it is still running", async t => {
  const host = startHost(t);
  const cwd = "/projects/a/chat";
  assert.deepEqual(await host.read(), { type: "ready" });

  const started = once(host.worker, "message");
  host.send({ id: "prompt", type: "prompt", cwd, message: "A" });
  assert.deepEqual(await started, ["prompt started"]);
  host.send({ id: "probe", type: "get_state", cwd });

  const reservation = await host.read();
  assert.deepEqual(await host.read(), { type: "response", id: "prompt", success: true, data: {} },
    "The prompt must acknowledge acceptance before a subsequent state query");
  assert.equal(reservation.type, "session");
  assert.equal(reservation.data.busy, true);
  assert.deepEqual(reservation.data.prompt, { type: "running", id: "prompt" });
  assert.equal((await host.read()).id, "probe");
});

async function submit(host, id, cwd) {
  const started = once(host.worker, "message");
  host.send({ id, type: "prompt", cwd, message: id });
  assert.deepEqual(await started, ["prompt started"]);
  const reservation = await host.read();
  assert.equal(reservation.data.busy, true);
  assert.deepEqual(reservation.data.prompt, { type: "running", id });
  assert.deepEqual(await host.read(), { type: "response", id, success: true, data: {} });
}

test("rewrite Pi host holds a cancelled prompt until it settles", async t => {
  const host = startHost(t);
  const cwd = "/projects/a/chat";
  await host.read();
  await submit(host, "first", cwd);

  host.send({ id: "stop", type: "cancel_prompt", cwd, promptId: "first" });
  const stopping = await host.read();
  assert.equal(stopping.data.busy, true);
  assert.deepEqual(stopping.data.prompt, { type: "stopping", id: "first" });
  await host.signal("abort");

  host.send({ id: "queued", type: "prompt", cwd, message: "Try again" });
  const blocked = await host.read();
  assert.equal(blocked.id, "queued");
  assert.equal(blocked.success, false);

  await host.signal("prompt");
  const finished = await host.read();
  assert.equal(finished.data.busy, false);
  assert.deepEqual(finished.data.prompt, { type: "finished", id: "first" });
  assert.deepEqual(await host.read(), { type: "response", id: "stop", success: true, data: {} });

  await submit(host, "second", cwd);
  host.send({ id: "late-stop", type: "cancel_prompt", cwd, promptId: "first" });
  assert.deepEqual(await host.read(), { type: "response", id: "late-stop", success: true, data: {} });

  await host.signal("prompt", "Provider failed");
  const failed = await host.read();
  assert.equal(failed.data.busy, false);
  assert.deepEqual(failed.data.prompt, { type: "finished", id: "second", error: "Provider failed" });
  host.send({ id: "probe", type: "get_state", cwd });
  assert.deepEqual(await host.read(), { type: "response", id: "probe", success: true, data: failed.data });
});

test("rewrite Pi host permits stopping again after an abort failure", async t => {
  const host = startHost(t);
  const cwd = "/projects/a/chat";
  await host.read();
  await submit(host, "prompt", cwd);

  host.send({ id: "stop", type: "cancel_prompt", cwd, promptId: "prompt" });
  assert.deepEqual((await host.read()).data.prompt, { type: "stopping", id: "prompt" });
  await host.signal("abort", "Abort failed");
  assert.deepEqual((await host.read()).data.prompt, { type: "running", id: "prompt" });
  assert.deepEqual(await host.read(), { type: "response", id: "stop", success: false, error: "Abort failed" });

  host.send({ id: "retry", type: "cancel_prompt", cwd, promptId: "prompt" });
  assert.deepEqual((await host.read()).data.prompt, { type: "stopping", id: "prompt" });
  await host.signal("prompt");
  host.send({ id: "probe", type: "get_state", cwd });
  const probe = await host.read();
  assert.equal(probe.id, "probe");
  assert.equal(probe.data.busy, true);
  assert.deepEqual(probe.data.prompt, { type: "stopping", id: "prompt" });

  await host.signal("abort");
  assert.deepEqual((await host.read()).data.prompt, { type: "finished", id: "prompt" });
  assert.deepEqual(await host.read(), { type: "response", id: "retry", success: true, data: {} });
});

test("rewrite Pi host releases the prompt reservation if admission fails", async t => {
  const host = startHost(t);
  const cwd = "/projects/a/chat";
  await host.read();
  await host.signal("snapshot", "Session snapshot failed");
  host.send({ id: "prompt", type: "prompt", cwd, message: "A" });
  assert.deepEqual(await host.read(), { type: "response", id: "prompt", success: false, error: "Session snapshot failed" });
  host.send({ id: "probe", type: "get_state", cwd });
  assert.equal((await host.read()).data.busy, false);
});

test("rewrite Pi host closes an idle session, suppresses later events, and reopens fresh", async t => {
  const host = startHost(t);
  const cwd = "/projects/a/chat";
  await host.read();

  host.send({ id: "open", type: "get_state", cwd });
  const opened = await host.read();
  assert.equal(opened.type, "response");
  assert.equal(opened.id, "open");
  assert.equal(opened.success, true);
  assert.equal(opened.data.sessionId, "session-1");

  host.send({ id: "close", type: "close_session", cwd });
  assert.deepEqual(await host.read(), { type: "response", id: "close", success: true, data: {} });
  assert.deepEqual(await host.stats(), [
    { sessionId: "session-1", unsubscribeCalls: 1, disposeCalls: 1 },
  ]);

  await host.emit(0, { type: "message_update", message: { role: "assistant", content: "late" } });
  await host.emit(0, { type: "compaction_end" });

  host.send({ id: "reopen", type: "get_state", cwd });
  const reopened = await host.read();
  assert.equal(reopened.type, "response");
  assert.equal(reopened.id, "reopen");
  assert.equal(reopened.success, true);
  assert.equal(reopened.data.sessionId, "session-2");
  assert.deepEqual(await host.stats(), [
    { sessionId: "session-1", unsubscribeCalls: 1, disposeCalls: 1 },
    { sessionId: "session-2", unsubscribeCalls: 0, disposeCalls: 0 },
  ]);
});

test("rewrite Pi host closes an unopened directory without error or dispose", async t => {
  const host = startHost(t);
  await host.read();

  host.send({ id: "close", type: "close_session", cwd: "/projects/unopened/chat" });
  assert.deepEqual(await host.read(), { type: "response", id: "close", success: true, data: {} });
  assert.deepEqual(await host.stats(), []);
});

test("rewrite Pi host skips closing while a prompt is active and disposes once finished", async t => {
  const host = startHost(t);
  const cwd = "/projects/a/chat";
  await host.read();
  await submit(host, "first", cwd);

  host.send({ id: "close-busy", type: "close_session", cwd });
  assert.deepEqual(await host.read(), { type: "response", id: "close-busy", success: true, data: {} });
  assert.deepEqual(await host.stats(), [
    { sessionId: "session-1", unsubscribeCalls: 0, disposeCalls: 0 },
  ]);

  await host.signal("prompt");
  const finished = await host.read();
  assert.equal(finished.type, "session");
  assert.equal(finished.data.busy, false);
  assert.deepEqual(finished.data.prompt, { type: "finished", id: "first" });

  host.send({ id: "close-idle", type: "close_session", cwd });
  assert.deepEqual(await host.read(), { type: "response", id: "close-idle", success: true, data: {} });
  assert.deepEqual(await host.stats(), [
    { sessionId: "session-1", unsubscribeCalls: 1, disposeCalls: 1 },
  ]);
});
