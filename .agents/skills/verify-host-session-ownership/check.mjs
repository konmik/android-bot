import assert from "node:assert/strict";
import { EventEmitter } from "node:events";
import { readFileSync } from "node:fs";
import { readFile } from "node:fs/promises";
import { createContext, SourceTextModule, SyntheticModule } from "node:vm";
import { pathToFileURL } from "node:url";

assert.equal(process.versions.node, "24.22.1", "Run with Node.js 24.22.1.");

const sourceUrl = new URL("../../../scripts/runtime/environment/host.mjs", import.meta.url);
const source = process.argv[2] === "--source-stdin" ? readFileSync(0, "utf8") : await readFile(sourceUrl, "utf8");
const sessionIds = ["11111111-1111-4111-8111-111111111111", "22222222-2222-4222-8222-222222222222"];
const maxStarts = 2;
let active;

class SessionMap extends Map {
  constructor(...args) {
    super(...args);
    active.sessions = this;
  }
}

const context = createContext({
  URL,
  Map: SessionMap,
  process: { env: {}, argv: [], on() {} },
});

const imports = {
  "node:readline": {
    createInterface({ input }) {
      assert.equal(input, active.input);
      const lines = new EventEmitter();
      lines.close = () => {
        if (active.closed) return;
        active.closed = true;
        lines.emit("close");
      };
      active.lines = lines;
      return lines;
    },
  },
  "node:url": { pathToFileURL },
  "./redact.mjs": { redact: value => JSON.stringify(value) },
};

const module = new SourceTextModule(source, {
  context,
  identifier: sourceUrl.href,
  initializeImportMeta(meta) { meta.url = sourceUrl.href; },
});
await module.link(specifier => {
  assert.ok(Object.hasOwn(imports, specifier), `Review new import: ${specifier}`);
  const values = imports[specifier];
  return new SyntheticModule(Object.keys(values), function () {
    for (const [key, value] of Object.entries(values)) this.setExport(key, value);
  }, { context });
});
await module.evaluate();

function openSession({ sessionId, send, fail }) {
  const index = sessionIds.indexOf(sessionId);
  assert.ok(index >= 0, "Review changed session ID.");
  const instance = {
    id: active.handles.length,
    session: index,
    live: true,
    startedAfterShutdown: active.closed,
    closing: false,
    commandsAfterClose: false,
    closeRequests: 0,
    send,
    fail,
    closeGate: null,
  };
  active.handles.push(instance);
  return {
    command() {
      if (instance.closing) instance.commandsAfterClose = true;
    },
    close() {
      instance.closing = true;
      instance.closeRequests++;
      if (!instance.closeGate) instance.closeGate = Promise.withResolvers();
      return instance.closeGate.promise;
    },
  };
}

async function flushMicrotasks() {
  for (let i = 0; i < 6; i++) await Promise.resolve();
}

async function setup() {
  active = { input: {}, closed: false, finished: false, handles: [], sessions: null };
  const run = active;
  run.host = module.namespace.createHost({
    input: run.input,
    output: { write() { return true; } },
    openSession,
  });
  run.host.finished.then(() => { run.finished = true; });
  await flushMicrotasks();
  return run;
}

function choices(run) {
  const actions = [];
  for (let session = 0; session < sessionIds.length; session++) {
    if (run.handles.filter(handle => handle.session === session).length < maxStarts) {
      actions.push(["open", session], ["open-settings", session]);
    }
    actions.push(["close", session], ["command", session]);
  }
  if (!run.closed) {
    actions.push(["host-close"], ["eof"]);
  }
  for (const handle of run.handles.filter(handle => handle.live)) {
    if (handle.closing) {
      actions.push(["close-done", handle.id], ["close-fail", handle.id]);
    } else {
      actions.push(["fail", handle.id], ["fatal-output", handle.id], ["output", handle.id]);
    }
  }
  return actions;
}

async function step(run, [type, id]) {
  const sessionId = sessionIds[id];
  if (type === "open" || type === "open-settings" || type === "close" || type === "command") {
    const settings = type === "open-settings";
    run.lines.emit("line", JSON.stringify({ type: settings ? "open" : type, sessionId, cwd: "/workspace",
      deviceOwner: `owner-${id}`, displayPolicy: "VirtualOnly", settings, command: { type: "prompt", message: "hello" } }));
  } else if (type === "eof") run.lines.close();
  else if (type === "host-close") run.host.close();
  else {
    const handle = run.handles[id];
    if (type === "close-done") {
      handle.live = false;
      handle.closeGate.resolve();
    } else if (type === "close-fail") {
      handle.live = false;
      handle.closeGate.reject(new Error("close failure"));
    } else if (type === "fail") {
      handle.fail("session failure");
    } else if (type === "fatal-output") {
      handle.send({ type: "fatal", error: "fatal output" });
    } else if (type === "output") {
      handle.send({ type: "ready" });
    }
  }
  await flushMicrotasks();
}

function invariant(run) {
  for (let session = 0; session < sessionIds.length; session++) {
    assert.ok(run.handles.filter(handle => handle.live && handle.session === session).length <= 1,
      `Two live sessions own conversation ${session + 1}`);
  }
  for (const handle of run.handles) {
    assert.equal(handle.startedAfterShutdown, false, `Session ${handle.id + 1} started after host shutdown`);
    assert.equal(handle.commandsAfterClose, false, `Commands reached closing session ${handle.id + 1}`);
    assert.ok(handle.closeRequests <= 1, `Session ${handle.id + 1} received duplicate close requests`);
  }
}

function key(run) {
  return JSON.stringify({
    closed: run.closed,
    finished: run.finished,
    handles: run.handles.map(handle => [handle.session, handle.live, handle.closing, handle.commandsAfterClose, handle.closeRequests]),
    sessions: [...run.sessions].map(([id, entry]) => [id, entry.phase, entry.fatalReported]),
  });
}

function describe([type, id]) {
  if (type === "open-settings") return `open settings session for conversation ${id + 1}`;
  if (type === "open" || type === "close" || type === "command") return `${type} conversation ${id + 1}`;
  if (type === "eof") return "host input ends";
  if (type === "host-close") return "host.close() runs";
  return `session ${id + 1}: ${type}`;
}

const queue = [[]];
const visited = new Set();
let transitions = 0;
let reachedFourStarts = false;
let reachedBothLive = false;
const started = performance.now();
try {
  for (let cursor = 0; cursor < queue.length; cursor++) {
    const path = queue[cursor];
    const run = await setup();
    for (const action of path) await step(run, action);
    const state = key(run);
    if (visited.has(state)) continue;
    visited.add(state);
    reachedFourStarts ||= run.handles.length === 4;
    reachedBothLive ||= sessionIds.every((_, session) => run.handles.some(handle => handle.session === session && handle.live));
    for (const action of choices(run)) {
      const branch = await setup();
      for (const previous of path) await step(branch, previous);
      await step(branch, action);
      transitions++;
      try { invariant(branch); }
      catch (error) {
        process.stderr.write(`FAIL: ${error.message}\n${[...path, action].map((item, index) => `${index + 1}. ${describe(item)}`).join("\n")}\n`);
        process.exitCode = 1;
        throw error;
      }
      if (!visited.has(key(branch))) queue.push([...path, action]);
    }
  }
  assert.ok(reachedFourStarts, "Exploration did not reach both session starts for both conversations.");
  assert.ok(reachedBothLive, "Exploration did not reach two different conversations running together.");
  process.stdout.write(`PASS: exclusive conversation ownership, no starts after host shutdown, no commands after close, idempotent close; ${visited.size} states, ${transitions} transitions; two conversations, two session starts each; ${((performance.now() - started) / 1000).toFixed(2)}s\n`);
} catch (error) {
  if (!process.exitCode) throw error;
}
