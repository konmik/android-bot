import assert from "node:assert/strict";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { test } from "node:test";
import { createPhoneExtension } from "../../scripts/runtime/environment/phone.mjs";

const source = process.env.MYBOT_DURABLE_SOURCE;

test("pinned Durable sends phone PNGs directly and prunes only prior phone images from provider requests", { skip: !source }, async () => {
  const load = path => import(pathToFileURL(join(source, path)));
  await load("packages/coding-agent/src/experimental/source-resolver.ts");
  const durable = await load("packages/durable/src/index.ts");
  const ai = await load("packages/ai/src/index.ts");
  const { BACKGROUND_CONTEXT: context } = await import("@earendil-works/chord/context");
  const png = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVQIHWP4z8DwHwAFgAI/ScLbtAAAAABJRU5ErkJggg==", "base64");
  const image = { type: "image", mimeType: "image/png", data: png.toString("base64") };
  let captures = 0;
  const extension = createPhoneExtension({
    ...durable, Type: ai.Type,
    readScreenshot: async () => png,
    request: async request => {
      captures++;
      assert.equal(request.command, "batch");
      assert.deepEqual(request.args.actions.map(action => action.command), ["screenshot"]);
      return { ok: true, result: { results: [{ command: "screenshot", result: {
        path: `/device-control/screenshots/frame-${captures}.png`, screenshotId: `frame-${captures}`,
        width: 1, height: 1, screenWidth: 2, screenHeight: 2,
      } }] } };
    },
  });
  const registry = durable.createRegistry();
  registry.install(extension);
  const faux = ai.fauxProvider();
  const models = ai.createModels();
  models.setProvider(faux.provider);
  const toolCall = (id, args = {}) => ai.fauxAssistantMessage([ai.fauxToolCall("phone", args, { id })], { stopReason: "toolUse" });
  const requests = [];
  faux.setResponses([
    request => { requests.push(request); return toolCall("first"); },
    request => { requests.push(request); return toolCall("second"); },
    request => { requests.push(request); return toolCall("disabled", { actions: [{ command: "find", text: "Settings" }] }); },
    request => { requests.push(request); return ai.fauxAssistantMessage([ai.fauxText("done")]); },
  ]);
  const reports = [];
  const harness = await durable.Harness.open(new durable.MemoryStorage(), { models, registry, onReport: error => reports.push(error) }, context);
  try {
    const root = await harness.root(context, { agent: { model: { provider: "faux", modelId: "faux-1" } } });
    const result = await (await root.submit({ type: "input", content: [image, { type: "text", text: "Capture twice" }] }, context)).wait(context);
    assert.equal(result.status, "done");
    assert.equal(requests.length, 4);
    assert.equal(captures, 2);
    const phoneMessages = requests[2].messages.filter(message => message.role === "toolResult" && message.toolName === "phone");
    assert.equal(phoneMessages.length, 2);
    assert.equal(phoneMessages[0].content.filter(block => block.type === "image").length, 0);
    assert.equal(phoneMessages[1].content.filter(block => block.type === "image").length, 1);
    assert.match(phoneMessages[0].content.find(block => block.type === "text").text, /frame-1/);
    assert.equal(requests[2].messages.find(message => message.role === "user").content.filter(block => block.type === "image").length, 1);
    assert.equal(requests[3].messages.find(message => message.toolCallId === "disabled").isError, true);
    const history = await root.entries({}, 100, undefined, context);
    const storedPhone = history.items.flatMap(entry => entry.model ?? []).filter(message => message.role === "toolResult" && message.toolName === "phone" && !message.isError);
    assert.equal(storedPhone.length, 2);
    assert.equal(storedPhone.flatMap(message => message.content).filter(block => block.type === "image").length, 2);
    assert.deepEqual(reports, []);
  } finally {
    await harness.close(context);
  }
});
