import assert from "node:assert/strict";
import { registerHooks } from "node:module";
import { mkdtemp, readFile, realpath, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { test } from "node:test";

const durable = "data:text/javascript," + encodeURIComponent(`
export const defineExtension = value => value;
export const wrapSection = (key, render) => ({ key, render });
export const section = (key, render) => render();
`);
const hook = registerHooks({
  resolve(specifier, context, nextResolve) {
    if (specifier === "@earendil-works/pi-durable") return { url: durable, shortCircuit: true };
    return nextResolve(specifier, context);
  },
});
const { createPromptSections } = await import("../../agent/extensions/prompt-sections/index.mjs");
hook.deregister();

async function fixture(t, contents) {
  const directory = await mkdtemp(join(tmpdir(), "prompt-sections-"));
  t.after(async () => {
    assert.equal(dirname(await realpath(directory)), await realpath(tmpdir()));
    await rm(directory, { recursive: true, force: true });
  });
  for (const [name, content] of Object.entries(contents)) await writeFile(join(directory, `${name}.md`), content);
  return directory;
}

test("prompt sections load built Markdown verbatim without a runtime app name", async t => {
  const previous = process.env.APP_NAME;
  delete process.env.APP_NAME;
  t.after(() => {
    if (previous !== undefined) process.env.APP_NAME = previous;
  });
  const content = "You are Configured app name, an Android automation bot.\n\n  Preserve whitespace.\n";
  const directory = await fixture(t, { preamble: content, tools: "" });
  const extension = await createPromptSections(directory);
  assert.deepEqual(extension.wraps.map(wrap => wrap.key), ["preamble", "tools"]);
  assert.equal(extension.wraps[0].render(), content);
  assert.equal(extension.wraps[1].render(), "");
});

test("prompt sections do not interpret variables at runtime", async t => {
  const content = "Literal {{APP_NAME}} text.\n";
  const directory = await fixture(t, { preamble: content });
  const extension = await createPromptSections(directory);
  assert.equal(extension.wraps[0].render(), await readFile(join(directory, "preamble.md"), "utf8"));
});
