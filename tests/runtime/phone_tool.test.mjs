import assert from "node:assert/strict";
import { test } from "node:test";
import { createPhoneExtension } from "../../scripts/runtime/environment/phone.mjs";

const png = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVQIHWP4z8DwHwAFgAI/ScLbtAAAAABJRU5ErkJggg==", "base64");
const Type = new Proxy({}, { get: (_target, type) => (...values) => ({ type, values }) });
const api = { conversationId: "first" };

function setup(options = {}) {
  const requests = [];
  let frame = 0;
  const extension = createPhoneExtension({
    Type,
    displayPolicy: "PhysicalAllowed",
    defineExtension: value => value,
    defineTool: value => value,
    hook: (task, handlers) => ({ task: task.definition.name, handlers }),
    GenerationTask: { definition: { name: "generation" } },
    readScreenshot: async () => png,
    request: async (request, options) => {
      requests.push({ ...request, signal: options.signal });
      return { ok: true, result: { results: request.args.actions.map(action => ({
        command: action.command,
        result: action.command === "screenshot"
          ? { path: `/device-control/screenshots/frame-${++frame}.png`, screenshotId: `frame-${frame}`, width: 1, height: 1, screenWidth: 2, screenHeight: 2 }
          : { success: true },
      })) } };
    },
    ...options,
  });
  return { requests, extension, run: (input = {}, conversation = api, context = {}) => extension.tools[0].execute(input, conversation, context) };
}

test("phone returns a PNG in the tool result and binds all gesture points to that frame", async () => {
  const { run, requests } = setup();
  const captured = await run();
  assert.equal(requests.length, 1);
  assert.deepEqual(requests[0].args.actions, [{ command: "screenshot", args: {}, timeoutMs: 10000 }]);
  assert.deepEqual(captured.output[1], { type: "image", data: png.toString("base64"), mimeType: "image/png" });
  const actions = [
    { command: "tap", x: 0.2, y: 0.4 },
    { command: "long-press", x: 0.1, y: 0.5, durationMs: 700 },
    { command: "swipe", x1: 0.1, y1: 0.7, x2: 0.8, y2: 0.2, durationMs: 400 },
  ];
  await run({ actions });
  assert.equal(requests.length, 2);
  assert.equal(requests[1].command, "batch");
  assert.deepEqual(requests[1].args.actions.slice(0, 3), actions.map(({ command, ...args }) => ({ command, args: { ...args, screenshotId: "frame-1" }, timeoutMs: 10000 })));
  assert.deepEqual(requests[1].args.actions.slice(3), [
    { command: "wait", args: { idle: true, quietMs: 300 }, timeoutMs: 10000 },
    { command: "screenshot", args: {}, timeoutMs: 10000 },
  ]);
  assert.equal(actions[0].screenshotId, undefined);
  await run({ actions: [{ command: "tap", x: 0.5, y: 0.5 }], screenshot: false });
  assert.equal(requests[2].args.actions[0].args.screenshotId, "frame-2");
});

test("a screenshot belongs only to its conversation and is forgotten after restart", async () => {
  const first = setup();
  await first.run();
  const tap = { actions: [{ command: "tap", x: 0, y: 0 }], screenshot: false };
  await assert.rejects(first.run(tap, { conversationId: "second" }), /screenshot/);
  assert.equal(first.requests.length, 1);
  const restarted = setup();
  await assert.rejects(restarted.run(tap), /screenshot/);
  assert.equal(restarted.requests.length, 0);
});

test("a failed screenshot read keeps the last image actually delivered to the model", async () => {
  let reads = 0;
  const { run, requests } = setup({ readScreenshot: async () => {
    if (++reads === 2) throw new Error("File missing");
    return png;
  } });
  await run();
  await assert.rejects(run(), /File missing/);
  await run({ actions: [{ command: "tap", x: 0, y: 0 }], screenshot: false });
  assert.equal(requests[2].args.actions[0].args.screenshotId, "frame-1");
});

test("a discarded image result cannot replace the frame supplied in the model request", async () => {
  const { run, requests, extension } = setup();
  const delivered = await run();
  await run();
  extension.hooks[0].handlers.beforeRequest({ messages: [
    { role: "toolResult", toolName: "phone", content: delivered.output },
  ] }, api);
  await run({ actions: [{ command: "tap", x: 0, y: 0 }], screenshot: false });
  assert.equal(requests[2].args.actions[0].args.screenshotId, "frame-1");
  extension.hooks[0].handlers.beforeRequest({ messages: [] }, api);
  await assert.rejects(run({ actions: [{ command: "tap", x: 0, y: 0 }], screenshot: false }), /screenshot/);
  assert.equal(requests.length, 3);
});

test("model requests hide private phone metadata while restoring exact historical frames", async () => {
  const frame = "f7c4eafa-d71f-45ec-b4c1-97c90426d417";
  const first = setup({ request: async () => ({ ok: true, result: { results: [{
    command: "screenshot", id: "request-uuid", owner: "owner-uuid",
    result: { screenshotId: frame, path: `/device-control/screenshots/${frame}.png`, width: 1, height: 1,
      displayId: 4, rotation: 0, screenWidth: 2, screenHeight: 2, scaleX: 2, scaleY: 2,
      sessionId: "session-uuid", generation: "generation-uuid" },
  }] } }) });
  const captured = await first.run();
  const messages = [{ role: "toolResult", toolName: "phone", content: captured.output }];
  const original = structuredClone(messages);
  const restarted = setup();
  const projected = restarted.extension.hooks[0].handlers.beforeRequest({ messages }, api).messages;
  assert.deepEqual(JSON.parse(projected[0].content[0].text), { results: [{ command: "screenshot", result: {
    width: 1, height: 1, displayId: 4, rotation: 0, screenWidth: 2, screenHeight: 2, scaleX: 2, scaleY: 2,
  } }] });
  assert.deepEqual(projected[0].content[1], captured.output[1]);
  assert.deepEqual(messages, original);
  await restarted.run({ actions: [{ command: "tap", x: 0, y: 0 }], screenshot: false });
  assert.equal(restarted.requests[0].args.actions[0].args.screenshotId, frame);
  restarted.extension.hooks[0].handlers.beforeRequest({ messages }, api);
  await restarted.run({ actions: [{ command: "swipe", x1: 0, y1: 0, x2: 1, y2: 1 }], screenshot: false });
  assert.equal(restarted.requests[1].args.actions[0].args.screenshotId, frame);
});

test("phone projection removes echoed frame metadata and keeps application values intact", () => {
  const { extension } = setup();
  const application = { id: "document-id", path: "/documents/report", screenshotId: "user-text" };
  const messages = [{ role: "toolResult", toolName: "phone", content: [{ type: "text", text: JSON.stringify({
    results: [{ command: "intent", args: { screenshotId: "private-frame", extras: application },
      result: { screenshotId: "private-frame", inputOwner: "private-owner", inputLease: "private-lease", launched: true, extras: application,
        screen: { screenshotId: "private-frame", width: 1, height: 1 } } }],
  }) }] }];
  const result = extension.hooks[0].handlers.beforeRequest({ messages }, api).messages;
  assert.deepEqual(JSON.parse(result[0].content[0].text), { results: [{ command: "intent", args: { extras: application },
    result: { launched: true, extras: application, screen: { width: 1, height: 1 } } }] });
});

test("a connection failure reaches the model without retrying the batch or reading a screenshot", async () => {
  let requests = 0;
  let reads = 0;
  const { run } = setup({
    request: async () => { requests++; return { ok: false, error: { code: "adb_disconnected", message: "Android debugging disconnected." } }; },
    readScreenshot: async () => { reads++; return png; },
  });
  await assert.rejects(run({ actions: [{ command: "press", action: "home" }, { command: "type", value: "hello" }] }),
    { code: "adb_disconnected", message: "Android debugging disconnected." });
  assert.equal(requests, 1);
  assert.equal(reads, 0);
});

test("cancellation is passed to the bridge and prevents image delivery", async () => {
  const controller = new AbortController();
  let receivedSignal;
  const { run } = setup({ request: async (_request, { signal }) => {
    receivedSignal = signal;
    controller.abort();
    return { ok: true, result: { results: [] } };
  } });
  await assert.rejects(run({}, api, { abortSignal: controller.signal }), error => error.name === "AbortError");
  assert.equal(receivedSignal, controller.signal);
  const cancelled = setup();
  await assert.rejects(cancelled.run({}, api, { abortSignal: controller.signal }), error => error.name === "AbortError");
  assert.equal(cancelled.requests.length, 0);
});

test("phone can omit screenshots and idle waits and rejects excessive batches before actions", async () => {
  const { run, requests } = setup();
  await run({ actions: [{ command: "type", value: "hello" }], screenshot: false });
  assert.deepEqual(requests[0].args.actions, [{ command: "type", args: { value: "hello" }, timeoutMs: 10000 }]);
  await run({ actions: [{ command: "press", action: "back" }], waitForIdle: false });
  assert.deepEqual(requests[1].args.actions.map(action => action.command), ["press", "screenshot"]);
  await run({ actions: [{ command: "wait", quietMs: 500 }] });
  assert.deepEqual(requests[2].args.actions, [
    { command: "wait", args: { quietMs: 500, idle: true }, timeoutMs: 30000 },
    { command: "screenshot", args: {}, timeoutMs: 10000 },
  ]);
  await assert.rejects(run({ actions: [{ command: "type", value: "hello", timeoutMs: 120000 }] }), /batch/);
  await assert.rejects(run({ screenshot: false }), /batch/);
  assert.equal(requests.length, 3);
});

test("hidden launch retains the connection and launch timeout budget", async () => {
  const { extension, run, requests } = setup();
  assert.match(extension.tools[0].description, /hidden: true/);
  assert.match(extension.tools[0].description, /virtual screen/);
  await run({ actions: [{ command: "intent", package: "com.android.settings", hidden: true }] });
  assert.equal(requests[0].args.actions[0].timeoutMs, 45000);
  assert.equal(requests[0].timeoutMs, 65000);
});

test("an invalid PNG does not establish a coordinate frame", async () => {
  const { run, requests } = setup({ readScreenshot: async () => Buffer.from("not an image") });
  await assert.rejects(run(), /PNG/);
  await assert.rejects(run({ actions: [{ command: "tap", x: 0, y: 0 }] }), /screenshot/);
  assert.equal(requests.length, 1);
});

test("model requests retain earlier phone screenshots without changing other images or history", () => {
  const image = { type: "image", data: "image", mimeType: "image/png" };
  const text = { type: "text", text: "result" };
  const messages = [
    { role: "user", content: [image, text] },
    { role: "toolResult", toolName: "phone", toolCallId: "first", content: [text, image], details: { width: 720 } },
    { role: "toolResult", toolName: "read", content: [image] },
    { role: "toolResult", toolName: "phone", toolCallId: "second", content: [text, image] },
    { role: "toolResult", toolName: "phone", content: [text] },
  ];
  const original = structuredClone(messages);
  const { extension } = setup();
  const result = extension.hooks[0].handlers.beforeRequest({ messages }, api).messages;
  assert.deepEqual(result, messages);
  assert.deepEqual(messages, original);
  assert.equal(result.length, messages.length);
});

test("model requests keep previous observations while coordinate input uses the latest screenshot", async () => {
  const nextPng = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=", "base64");
  let reads = 0;
  const captured = setup({ readScreenshot: async () => ++reads === 1 ? png : nextPng });
  const first = await captured.run();
  const second = await captured.run();
  const messages = [
    { role: "toolResult", toolName: "phone", content: first.output },
    { role: "toolResult", toolName: "phone", content: second.output },
  ];
  const original = structuredClone(messages);
  const resumed = setup();
  const projected = resumed.extension.hooks[0].handlers.beforeRequest({ messages }, api).messages;
  assert.deepEqual(projected.flatMap(message => message.content.filter(block => block.type === "image")), [
    { type: "image", data: png.toString("base64"), mimeType: "image/png" },
    { type: "image", data: nextPng.toString("base64"), mimeType: "image/png" },
  ]);
  assert.deepEqual(messages, original);
  await resumed.run({ actions: [{ command: "tap", x: 0, y: 0 }], screenshot: false });
  assert.equal(resumed.requests[0].args.actions[0].args.screenshotId, "frame-2");
});


test("virtual phone capabilities require launch first and expose only scoped navigation", async () => {
  const { extension, run, requests } = setup({ displayPolicy: "VirtualOnly" });
  assert.match(extension.tools[0].description, /Launch an app/);
  const schema = JSON.stringify(extension.tools[0].parameters);
  assert.ok(schema.includes("back"));
  for (const excluded of ["hidden", "home", "recents", "notifications", "quick-settings"]) assert.ok(!schema.includes(excluded));
  await run({ actions: [{ command: "intent", package: "com.example" }], screenshot: false });
  assert.equal(requests[0].args.actions[0].timeoutMs, 45000);
  for (const action of [{ command: "intent", hidden: false }, { command: "press", action: "home" }]) {
    await assert.rejects(run({ actions: [{ command: "type", value: "before" }, action], screenshot: false }), { code: "policy_denied" });
  }
  assert.equal(requests.length, 1);
});

test("phone policy cannot be selected by tool input", async () => {
  const { run, requests } = setup({ displayPolicy: "VirtualOnly" });
  await assert.rejects(run({ displayPolicy: "PhysicalAllowed", actions: [{ command: "intent", hidden: false }], screenshot: false }), { code: "policy_denied" });
  assert.equal(requests.length, 0);
});

test("installed-app lookup works before virtual launch and returns Android app records without screenshots", async () => {
  const calls = [];
  let reads = 0;
  const apps = { apps: [{ name: "Waterfox", package: "net.waterfox.android.release", launchers: [
    { name: "Waterfox", component: "net.waterfox.android.release/.App" },
  ] }] };
  const { run } = setup({
    displayPolicy: "VirtualOnly",
    readScreenshot: async () => { reads++; return png; },
    request: async (request, options) => {
      calls.push({ request, signal: options.signal });
      return { ok: true, result: apps };
    },
  });
  const controller = new AbortController();
  const result = await run({ apps: { query: "Waterfox" } }, api, { abortSignal: controller.signal });
  assert.deepEqual(calls, [{ request: { command: "apps", args: { query: "Waterfox" }, timeoutMs: 10000 }, signal: controller.signal }]);
  assert.deepEqual(result.output, [{ type: "text", text: JSON.stringify(apps) }]);
  assert.equal(reads, 0);
  await run({ apps: {} });
  assert.deepEqual(calls[1].request, { command: "apps", args: {}, timeoutMs: 10000 });
});

test("installed-app lookup rejects invalid and mixed control requests before IO", async () => {
  const { run, requests } = setup();
  for (const input of [
    { apps: null }, { apps: [] }, { apps: "Waterfox" }, { apps: { query: 3 } },
    { apps: { query: null } }, { apps: { hidden: true } },
    { apps: {}, actions: [] }, { apps: {}, screenshot: false }, { apps: {}, waitForIdle: false },
  ]) await assert.rejects(run(input));
  assert.equal(requests.length, 0);
});

test("installed-app lookup preserves backend failures and respects cancellation", async () => {
  const { run } = setup({ request: async () => ({ ok: false, error: { code: "adb_disconnected", message: "Connect Android debugging" } }) });
  await assert.rejects(run({ apps: {} }), { code: "adb_disconnected", message: "Connect Android debugging" });
  const controller = new AbortController();
  controller.abort();
  const cancelled = setup();
  await assert.rejects(cancelled.run({ apps: {} }, api, { abortSignal: controller.signal }), { name: "AbortError" });
  assert.equal(cancelled.requests.length, 0);
});

test("installed-app lookup keeps the last screenshot available for later coordinate input", async () => {
  const calls = [];
  const { run } = setup({ request: async request => {
    calls.push(request);
    return { ok: true, result: request.command === "apps" ? { apps: [] } : {
      results: request.args.actions.map(action => ({ command: action.command, result: action.command === "screenshot"
        ? { path: "/device-control/screenshots/kept-frame.png", screenshotId: "kept-frame", width: 1, height: 1 }
        : { success: true } })),
    } };
  } });
  await run();
  await run({ apps: {} });
  await run({ actions: [{ command: "tap", x: 0, y: 0 }], screenshot: false });
  assert.equal(calls[1].command, "apps");
  assert.deepEqual(calls[2].args.actions, [{ command: "tap", args: { x: 0, y: 0, screenshotId: "kept-frame" }, timeoutMs: 10000 }]);
});
