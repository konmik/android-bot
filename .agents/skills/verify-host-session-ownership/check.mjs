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

class Worker extends EventEmitter {
  constructor(url, options) {
    super();
    this.id = active.workers.length;
    this.session = sessionIds.indexOf(options.env.PI_CODING_AGENT_DIR.slice("/sessions/".length));
    assert.ok(this.session >= 0, "Review changed worker session directory.");
    this.live = true;
    this.startedAfterShutdown = active.closed;
    this.ended = false;
    this.terminated = false;
    this.commandsAfterClose = false;
    this.closeRequests = 0;
    this.stdout = new EventEmitter();
    this.stderr = new EventEmitter();
    this.stdin = new EventEmitter();
    this.stdin.write = () => {
      if (this.ended) this.commandsAfterClose = true;
      return true;
    };
    this.stdin.end = () => { this.ended = true; this.closeRequests++; };
    active.workers.push(this);
  }

  terminate() {
    this.terminated = true;
    return Promise.resolve(0);
  }
}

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
  setTimeout(callback, delay) {
    assert.equal(delay, 5000);
    const timer = { callback, pending: true };
    active.timers.push(timer);
    return timer;
  },
  clearTimeout(timer) { if (timer) timer.pending = false; },
});

const imports = {
  "node:worker_threads": { Worker },
  "node:readline": {
    createInterface({ input }) {
      if (input !== active.input) return input;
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

async function setup() {
  active = { input: {}, closed: false, finished: false, workers: [], timers: [], sessions: null };
  const run = active;
  run.host = module.namespace.createHost({
    input: run.input,
    output: { write() { return true; } },
    errors: { write() { return true; } },
  });
  run.host.finished.then(() => { run.finished = true; });
  await Promise.resolve();
  return run;
}

function choices(run) {
  const actions = [];
  for (let session = 0; session < sessionIds.length; session++) {
    if (run.workers.filter(worker => worker.session === session).length < maxStarts) {
      actions.push(["open", session], ["open-settings", session]);
    }
    actions.push(["close", session], ["command", session]);
  }
  if (!run.closed) {
    actions.push(["host-close"], ["eof"]);
  }
  for (const worker of run.workers.filter(worker => worker.live)) {
    actions.push(["exit", worker.id], ["error", worker.id], ["invalid-output", worker.id], ["fatal-output", worker.id], ["output", worker.id]);
  }
  run.timers.forEach((timer, id) => { if (timer.pending) actions.push(["timeout", id]); });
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
  else if (type === "timeout") {
    run.timers[id].pending = false;
    run.timers[id].callback();
  } else {
    const worker = run.workers[id];
    if (type === "exit") {
      worker.live = false;
      worker.emit("exit", 0);
    } else if (type === "error") worker.emit("error", new Error("worker failure"));
    else worker.stdout.emit("line", type === "invalid-output" ? "{" : JSON.stringify({ type: type === "fatal-output" ? "fatal" : "ready" }));
  }
  await Promise.resolve();
}

function invariant(run) {
  for (let session = 0; session < sessionIds.length; session++) {
    assert.ok(run.workers.filter(worker => worker.live && worker.session === session).length <= 1,
      `Two live workers own conversation ${session + 1}`);
  }
  for (const worker of run.workers) {
    assert.equal(worker.startedAfterShutdown, false, `Worker ${worker.id + 1} started after host shutdown`);
    assert.equal(worker.commandsAfterClose, false, `Commands reached closing worker ${worker.id + 1}`);
    assert.ok(worker.closeRequests <= 1, `Worker ${worker.id + 1} received duplicate close requests`);
  }
}

function key(run) {
  return JSON.stringify({
    closed: run.closed,
    finished: run.finished,
    workers: run.workers.map(worker => [worker.session, worker.live, worker.ended, worker.terminated, worker.commandsAfterClose, worker.closeRequests]),
    sessions: [...run.sessions].map(([id, entry]) => [id, entry.worker.id, entry.state,
      entry.timeout ? run.timers.indexOf(entry.timeout) : -1]),
    timers: run.timers.map(timer => timer.pending),
  });
}

function describe([type, id]) {
  if (type === "open-settings") return `open settings worker for conversation ${id + 1}`;
  if (type === "open" || type === "close" || type === "command") return `${type} conversation ${id + 1}`;
  if (type === "eof") return "host input ends";
  if (type === "host-close") return "host.close() runs";
  if (type === "timeout") return `close timeout ${id + 1} fires`;
  return `worker ${id + 1}: ${type}`;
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
    reachedFourStarts ||= run.workers.length === 4;
    reachedBothLive ||= sessionIds.every((_, session) => run.workers.some(worker => worker.session === session && worker.live));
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
  assert.ok(reachedFourStarts, "Exploration did not reach both worker starts for both conversations.");
  assert.ok(reachedBothLive, "Exploration did not reach two different conversations running together.");
  process.stdout.write(`PASS: exclusive conversation ownership, no starts after host shutdown, no commands after close, idempotent close; ${visited.size} states, ${transitions} transitions; two conversations, two worker starts each; ${((performance.now() - started) / 1000).toFixed(2)}s\n`);
} catch (error) {
  if (!process.exitCode) throw error;
}
