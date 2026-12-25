import assert from "node:assert/strict";
import { mkdir, mkdtemp, readFile, realpath, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { test } from "node:test";
import { prepareWorkspace } from "../../scripts/runtime/environment/workspace.mjs";

const bundledInstructions = new URL("../../agent/workspace/AGENTS.md", import.meta.url);

async function fixture(t) {
  const root = await mkdtemp(join(tmpdir(), "com.zoffl.android.bot-workspace-"));
  t.after(async () => {
    assert.equal(dirname(await realpath(root)), await realpath(tmpdir()));
    await rm(root, { recursive: true, force: true });
  });
  return { root, workspace: join(root, "workspace") };
}

test("a new workspace receives the bundled session instructions", async t => {
  const { workspace } = await fixture(t);
  await prepareWorkspace(workspace, bundledInstructions);
  assert.deepEqual(await readFile(join(workspace, "AGENTS.md")), await readFile(bundledInstructions));
});

test("repeated workspace preparation preserves existing instructions and files", async t => {
  const { workspace } = await fixture(t);
  await prepareWorkspace(workspace, bundledInstructions);
  await writeFile(join(workspace, "AGENTS.md"), "User instructions.");
  await writeFile(join(workspace, "notes.txt"), "Keep these notes.");
  await prepareWorkspace(workspace, bundledInstructions);
  await prepareWorkspace(workspace, bundledInstructions);
  assert.equal(await readFile(join(workspace, "AGENTS.md"), "utf8"), "User instructions.");
  assert.equal(await readFile(join(workspace, "notes.txt"), "utf8"), "Keep these notes.");
});

test("an existing workspace without instructions receives the default file", async t => {
  const { workspace } = await fixture(t);
  await mkdir(workspace);
  await writeFile(join(workspace, "notes.txt"), "Existing workspace.");
  await prepareWorkspace(workspace, bundledInstructions);
  assert.deepEqual(await readFile(join(workspace, "AGENTS.md")), await readFile(bundledInstructions));
  assert.equal(await readFile(join(workspace, "notes.txt"), "utf8"), "Existing workspace.");
});

test("workspace preparation propagates errors other than existing instructions", async t => {
  const { root, workspace } = await fixture(t);
  await assert.rejects(prepareWorkspace(workspace, join(root, "missing.md")), { code: "ENOENT" });
  const blocked = join(root, "blocked");
  await writeFile(blocked, "A file cannot be a workspace.");
  await assert.rejects(prepareWorkspace(blocked, bundledInstructions));
});
