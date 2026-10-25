import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { BACKGROUND_CONTEXT } from "@earendil-works/chord/context";
import { createModels } from "@earendil-works/pi-ai/models";
import { fauxAssistantMessage, fauxProvider } from "@earendil-works/pi-ai/providers/faux";
import { createRegistry, defineExtension, Harness, MemoryStorage, section } from "@earendil-works/pi-durable";
import { createPromptSections } from "../index.mjs";

const original = {
  preamble: "Original assistant.",
  tools: "<tools>\nOriginal tools.\n</tools>",
  rules: "<rules>\nOriginal rules.\n</rules>",
  docs: "<docs>\nOriginal docs.\n</docs>",
  project_context: "<project_context>\nOriginal project.\n</project_context>",
  skills: "<skills>\nOriginal skills.\n</skills>",
  cwd: "<cwd>\n/workspace\n</cwd>",
};

async function directory(t) {
  const path = await mkdtemp(join(tmpdir(), "mybot-prompt-sections-"));
  t.after(() => rm(path, { recursive: true, force: true }));
  return path;
}

async function modelPrompt(t, extension, base = original) {
  const faux = fauxProvider();
  const models = createModels();
  models.setProvider(faux.provider);
  let request;
  faux.setResponses([context => {
    request = context;
    return fauxAssistantMessage("Done.");
  }]);
  const registry = createRegistry();
  registry.install(defineExtension({
    name: "base-prompt",
    sections: Object.entries(base).map(([key, text]) => section(key, () => text, { tag: false })),
  }));
  registry.install(extension);
  const errors = [];
  const harness = await Harness.open(new MemoryStorage(), { models, registry, onReport: error => errors.push(error) }, BACKGROUND_CONTEXT);
  t.after(() => harness.close(BACKGROUND_CONTEXT));
  const root = await harness.root(BACKGROUND_CONTEXT, { agent: { model: { provider: "faux", modelId: "faux-1" } } });
  await (await root.submit({ type: "input", content: "Answer." }, BACKGROUND_CONTEXT)).wait(BACKGROUND_CONTEXT);
  assert.equal(faux.state.callCount, 1);
  assert.deepEqual(errors, []);
  const sections = new Map();
  for (const message of request.messages) {
    if (message.role !== "system") continue;
    for (const [key, value] of Object.entries(message.sections ?? {})) {
      if (value === null) sections.delete(key);
      else sections.set(key, value);
    }
  }
  return Object.fromEntries(sections);
}

test("missing section files preserve the model's original prompt", async t => {
  const path = await directory(t);
  assert.deepEqual(await modelPrompt(t, await createPromptSections(path)), original);
  assert.deepEqual(await modelPrompt(t, await createPromptSections(join(path, "missing"))), original);
});

test("supplied Markdown replaces only matching sections without escaping or duplicate tags", async t => {
  const path = await directory(t);
  await writeFile(join(path, "preamble.md"), "You are MyBot.\n");
  await writeFile(join(path, "rules.md"), "<policy>Keep A & B.</policy>\n");
  await writeFile(join(path, "unknown.md"), "Do not add this section.");
  assert.deepEqual(await modelPrompt(t, await createPromptSections(path)), {
    ...original,
    preamble: "You are MyBot.\n",
    rules: "<rules>\n<policy>Keep A & B.</policy>\n\n</rules>",
  });
});

test("all supported sections can be replaced while preserving the host's section order", async t => {
  const path = await directory(t);
  const base = Object.fromEntries(Object.entries(original).reverse());
  for (const key of Object.keys(original)) await writeFile(join(path, `${key}.md`), `Replacement ${key}.`);
  const prompt = await modelPrompt(t, await createPromptSections(path), base);
  assert.deepEqual(Object.keys(prompt), Object.keys(base));
  assert.deepEqual(prompt, {
    cwd: "<cwd>\nReplacement cwd.\n</cwd>",
    skills: "<skills>\nReplacement skills.\n</skills>",
    project_context: "<project_context>\nReplacement project_context.\n</project_context>",
    docs: "<docs>\nReplacement docs.\n</docs>",
    rules: "<rules>\nReplacement rules.\n</rules>",
    tools: "<tools>\nReplacement tools.\n</tools>",
    preamble: "Replacement preamble.",
  });
});

test("empty files and whitespace remain supplied replacements", async t => {
  const path = await directory(t);
  await writeFile(join(path, "preamble.md"), "");
  await writeFile(join(path, "rules.md"), "");
  await writeFile(join(path, "docs.md"), " \n\n ");
  assert.deepEqual(await modelPrompt(t, await createPromptSections(path)), {
    ...original,
    preamble: "",
    rules: "<rules>\n\n</rules>",
    docs: "<docs>\n \n\n \n</docs>",
  });
});

test("supplied project context replaces an original section that renders no content", async t => {
  const path = await directory(t);
  await writeFile(join(path, "project_context.md"), "Project instructions.");
  assert.deepEqual(await modelPrompt(t, await createPromptSections(path), { ...original, project_context: undefined }), {
    ...original,
    project_context: "<project_context>\nProject instructions.\n</project_context>",
  });
});

test("a replacement does not introduce a section absent from the host", async t => {
  const path = await directory(t);
  await writeFile(join(path, "docs.md"), "Replacement documentation.");
  assert.deepEqual(await modelPrompt(t, await createPromptSections(path), { preamble: original.preamble }), {
    preamble: original.preamble,
  });
});

test("replacement files are read once when the extension is created", async t => {
  const path = await directory(t);
  await writeFile(join(path, "rules.md"), "Initial rules.");
  const extension = await createPromptSections(path);
  await writeFile(join(path, "rules.md"), "Changed rules.");
  assert.deepEqual(await modelPrompt(t, extension), { ...original, rules: "<rules>\nInitial rules.\n</rules>" });
});

test("invalid section files reject initialization", async t => {
  const path = await directory(t);
  await mkdir(join(path, "rules.md"));
  await assert.rejects(createPromptSections(path), { code: "EISDIR" });
});
