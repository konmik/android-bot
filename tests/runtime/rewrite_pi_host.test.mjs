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
  const session = {
    sessionId: "session-a",
    isIdle: true,
    messages: [],
    agent: { state: {} },
    sessionManager: { getSessionName: mock.fn() },
    subscribe: mock.fn(),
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

  const mockUrl = "data:text/javascript,";
  const hooks = registerHooks({
    resolve(specifier, context, nextResolve) {
      if (specifier === "@earendil-works/pi-coding-agent") return { url: mockUrl, shortCircuit: true };
      return nextResolve(specifier, context);
    },
  });
  mock.module(mockUrl, { exports: {
    createAgentSessionServices: mock.fn(),
    createAgentSessionFromServices: mock.fn(() => ({ session })),
    SessionManager: { list: mock.fn(() => []), create: mock.fn() },
    SettingsManager: { inMemory: mock.fn() },
  } });
  parentPort.on("message", ({ operation, error }) => {
    if (operation === "snapshot") {
      session.sessionManager.getSessionName.mock.mockImplementationOnce(() => { throw new Error(error); });
    } else {
      const pending = operation === "prompt" ? prompt : abort;
      if (error === undefined) pending.resolve();
      else pending.reject(new Error(error));
    }
    parentPort.postMessage(operation);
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
