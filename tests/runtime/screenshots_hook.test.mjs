import assert from "node:assert/strict";
import { test } from "node:test";
import { createScreenshotAttachmentExtension } from "../../scripts/runtime/environment/screenshots.mjs";

const png1x1 = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVQIHWP4z8DwHwAFgAI/ScLbtAAAAABJRU5ErkJggg==", "base64");
const png1x1Alt = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=", "base64");

function setup(options = {}) {
  const reads = [];
  const ToolTask = { definition: { name: "tool" } };
  const extension = createScreenshotAttachmentExtension({
    defineExtension: value => value,
    hook: (task, handlers) => ({ task, handlers }),
    ToolTask,
    readScreenshot: async (filePath, readOptions) => {
      reads.push({ filePath, signal: readOptions?.signal });
      return png1x1;
    },
    ...options,
  });
  return {
    extension,
    reads,
    ToolTask,
    afterTool: (call, result, context = {}) => extension.hooks[0].handlers.afterTool(call, result, {}, context),
  };
}

test("screenshot attachment extension registers zero tools and hooks ToolTask.afterTool", () => {
  const { extension, ToolTask } = setup();
  assert.equal(extension.name, "device-screenshots");
  assert.equal(Object.hasOwn(extension, "tools"), false);
  assert.equal(extension.hooks.length, 1);
  assert.equal(extension.hooks[0].task, ToolTask);
  assert.equal(typeof extension.hooks[0].handlers.afterTool, "function");
});

test("afterTool attaches a verified PNG image for control.mjs screenshot bash results", async () => {
  const { afterTool, reads } = setup();
  const payload = {
    ok: true,
    result: { path: "/device-control/screenshots/frame-1.png", width: 1, height: 1, screenWidth: 2, screenHeight: 2 },
  };
  const result = { output: [{ type: "text", text: JSON.stringify(payload) + "\n" }], details: { exitCode: 0 } };
  const updated = await afterTool({ name: "bash" }, result);
  assert.deepEqual(reads, [{ filePath: "/device-control/screenshots/frame-1.png", signal: undefined }]);
  assert.equal(updated.details.exitCode, 0);
  assert.deepEqual(updated.output, [
    result.output[0],
    { type: "image", data: png1x1.toString("base64"), mimeType: "image/png" },
  ]);
});

test("afterTool attaches the last screenshot PNG from control.mjs batch bash results", async () => {
  const { afterTool, reads } = setup({
    readScreenshot: async (filePath, readOptions) => {
      reads.push({ filePath, signal: readOptions?.signal });
      return png1x1Alt;
    },
  });
  const payload = {
    ok: true,
    result: {
      results: [
        { command: "screenshot", result: { path: "/device-control/screenshots/older-1.png", width: 1, height: 1 } },
        { command: "tap", result: { performed: true } },
        { command: "screenshot", result: { path: "/device-control/screenshots/final-2.png", width: 1, height: 1 } },
      ],
    },
  };
  const result = { output: [{ type: "text", text: "running batch\n" + JSON.stringify(payload) + "\n" }] };
  const updated = await afterTool({ name: "bash" }, result);
  assert.deepEqual(reads, [{ filePath: "/device-control/screenshots/final-2.png", signal: undefined }]);
  assert.deepEqual(updated.output, [
    result.output[0],
    { type: "image", data: png1x1Alt.toString("base64"), mimeType: "image/png" },
  ]);
});

test("afterTool ignores non-bash tools, error results, normal text, and non-screenshot outputs", async () => {
  const { afterTool, reads } = setup();
  const screenshotOutput = {
    output: [{ type: "text", text: JSON.stringify({ ok: true, result: { path: "/device-control/screenshots/frame-1.png", width: 1, height: 1 } }) }],
  };
  const cases = [
    [{ name: "read" }, screenshotOutput],
    [{ name: "bash" }, { ...screenshotOutput, isError: true }],
    [{ name: "bash" }, { output: null }],
    [{ name: "bash" }, { output: [{ type: "text", text: "plain shell output\ndone" }] }],
    [{ name: "bash" }, { output: [{ type: "text", text: JSON.stringify({ ok: false, error: { code: "busy", message: "Busy" } }) }] }],
    [{ name: "bash" }, { output: [{ type: "text", text: JSON.stringify({ ok: true, result: { status: "idle" } }) }] }],
    [{ name: "bash" }, { output: [{ type: "text", text: JSON.stringify({ ok: true, result: { results: [{ command: "tap", result: { performed: true } }] } }) }] }],
  ];
  for (const [call, result] of cases) {
    const updated = await afterTool(call, result);
    assert.deepEqual(updated, result);
  }
  assert.equal(reads.length, 0);
});

test("afterTool rejects invalid screenshot paths and dimensions without reading files", async () => {
  const { afterTool, reads } = setup();
  const candidates = [
    { path: "/device-control/screenshots/../secret.png", width: 1, height: 1 },
    { path: "/tmp/frame-1.png", width: 1, height: 1 },
    { path: "/device-control/screenshots/frame-1.jpg", width: 1, height: 1 },
    { path: "/device-control/screenshots/sub/frame-1.png", width: 1, height: 1 },
    { path: "/device-control/screenshots/frame-1.png", width: 0, height: 1 },
    { path: "/device-control/screenshots/frame-1.png", width: 1, height: -1 },
    { path: "/device-control/screenshots/frame-1.png", width: 1.5, height: 1 },
    { path: "/device-control/screenshots/frame-1.png" },
  ];
  for (const candidate of candidates) {
    const result = { output: [{ type: "text", text: JSON.stringify({ ok: true, result: candidate }) }] };
    const updated = await afterTool({ name: "bash" }, result);
    assert.deepEqual(updated, result);
  }
  assert.equal(reads.length, 0);
});

test("afterTool skips attachment on invalid PNG bytes, mismatched dimensions, or read errors", async () => {
  const validPayload = {
    output: [{ type: "text", text: JSON.stringify({ ok: true, result: { path: "/device-control/screenshots/frame-1.png", width: 1, height: 1 } }) }],
  };
  const mismatchedPayload = {
    output: [{ type: "text", text: JSON.stringify({ ok: true, result: { path: "/device-control/screenshots/frame-1.png", width: 2, height: 1 } }) }],
  };
  assert.deepEqual(await setup({ readScreenshot: async () => Buffer.from("not a png") }).afterTool({ name: "bash" }, validPayload), validPayload);
  assert.deepEqual(await setup({ readScreenshot: async () => png1x1 }).afterTool({ name: "bash" }, mismatchedPayload), mismatchedPayload);
  assert.deepEqual(await setup({ readScreenshot: async () => { throw new Error("ENOENT"); } }).afterTool({ name: "bash" }, validPayload), validPayload);
});

test("afterTool propagates aborts before, during, and after reading screenshots", async () => {
  const result = {
    output: [{ type: "text", text: JSON.stringify({ ok: true, result: { path: "/device-control/screenshots/frame-1.png", width: 1, height: 1 } }) }],
  };
  const preAborted = new AbortController();
  preAborted.abort();
  const before = setup();
  await assert.rejects(before.afterTool({ name: "bash" }, result, { abortSignal: preAborted.signal }), { name: "AbortError" });
  assert.equal(before.reads.length, 0);

  const during = new AbortController();
  const duringHook = setup({
    readScreenshot: async (_filePath, { signal }) => {
      assert.equal(signal, during.signal);
      during.abort();
      throw Object.assign(new Error("Aborted"), { name: "AbortError" });
    },
  });
  await assert.rejects(duringHook.afterTool({ name: "bash" }, result, { abortSignal: during.signal }), { name: "AbortError" });

  const after = new AbortController();
  const afterHook = setup({
    readScreenshot: async () => {
      after.abort();
      return png1x1;
    },
  });
  await assert.rejects(afterHook.afterTool({ name: "bash" }, result, { abortSignal: after.signal }), { name: "AbortError" });
});
