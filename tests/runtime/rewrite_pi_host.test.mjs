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
  const prompt = Promise.withResolvers();
  const session = {
    sessionId: "session-a",
    isIdle: true,
    messages: [],
    agent: { state: {} },
    sessionManager: { getSessionName: mock.fn() },
    subscribe: mock.fn(),
    prompt: mock.fn(() => {
      parentPort.postMessage("prompt started");
      return prompt.promise;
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
  parentPort.on("message", prompt.resolve);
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
