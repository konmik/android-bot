import assert from "node:assert/strict";
import { readFile, writeFile } from "node:fs/promises";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const sourceUrl = new URL("../../../scripts/runtime/environment/host.mjs", import.meta.url);
const checker = fileURLToPath(new URL("./check.mjs", import.meta.url));
const original = await readFile(sourceUrl);
const source = original.toString("utf8");
const variants = [
  ["duplicate opens", " || sessions.has(sessionId)", "", /FAIL: Two live workers own conversation/],
  ["release before worker exit", "if (entry) dispatch(entry, { type: \"close\" });", "if (entry) { sessions.delete(sessionId); dispatch(entry, { type: \"close\" }); }", /FAIL: Two live workers own conversation/],
  ["commands after close", "state.phase === \"running\" ? \"write\" : \"reject\"", "\"write\"", /FAIL: Commands reached closing worker/],
  ["duplicate close requests", "return state.phase === \"running\"", "return true", /FAIL: Worker \d+ received duplicate close requests/],
];

function check() {
  const result = spawnSync(process.execPath, ["--experimental-vm-modules", "--disable-warning=ExperimentalWarning", checker], { encoding: "utf8" });
  if (result.error) throw result.error;
  return result;
}

const baseline = check();
assert.equal(baseline.status, 0, baseline.stderr);
process.stdout.write(baseline.stdout);
try {
  for (const [name, before, after, expected] of variants) {
    assert.equal(source.split(before).length, 2, `Review mutation target: ${name}`);
    await writeFile(sourceUrl, source.replace(before, after));
    const broken = check();
    assert.equal(broken.status, 1, `${name} did not fail: ${broken.stdout}${broken.stderr}`);
    assert.match(broken.stderr, expected);
    process.stdout.write(`${name}: caught\n${broken.stderr}`);
  }
} finally {
  await writeFile(sourceUrl, original);
}
assert.deepEqual(await readFile(sourceUrl), original);
const restored = check();
assert.equal(restored.status, 0, restored.stderr);
process.stdout.write(restored.stdout);
