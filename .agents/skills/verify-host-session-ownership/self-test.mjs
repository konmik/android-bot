import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const sourceUrl = new URL("../../../scripts/runtime/environment/host.mjs", import.meta.url);
const checker = fileURLToPath(new URL("./check.mjs", import.meta.url));
const original = await readFile(sourceUrl);
const source = original.toString("utf8");
const variants = [
  ["duplicate opens", " || sessions.has(sessionId)", "", /FAIL: Two live workers own conversation/],
  ["settings open bypasses reservation", " || sessions.has(sessionId)", " || (!command.settings && sessions.has(sessionId))", /FAIL: Two live workers own conversation[\s\S]*open settings worker/],
  ["release before worker exit", "if (entry) dispatch(entry, { type: \"close\" });", "if (entry) { sessions.delete(sessionId); dispatch(entry, { type: \"close\" }); }", /FAIL: Two live workers own conversation/],
  ["release on close timeout", "void entry.worker.terminate();", "sessions.delete(entry.sessionId); void entry.worker.terminate();", /FAIL: Two live workers own conversation[\s\S]*close timeout/],
  ["open after shutdown", 'if (closing) throw new Error("The agent host is closing.");', "", /FAIL: Worker \d+ started after host shutdown[\s\S]*host\.close\(\) runs/],
  ["commands after close", "state.phase === \"running\" ? \"write\" : \"reject\"", "\"write\"", /FAIL: Commands reached closing worker/],
  ["duplicate close requests", "return state.phase === \"running\"", "return true", /FAIL: Worker \d+ received duplicate close requests/],
];

function check(input) {
  const args = ["--experimental-vm-modules", "--disable-warning=ExperimentalWarning", checker];
  if (input !== undefined) args.push("--source-stdin");
  const result = spawnSync(process.execPath, args, { encoding: "utf8", input });
  if (result.error) throw result.error;
  return result;
}

const baseline = check();
assert.equal(baseline.status, 0, baseline.stderr);
process.stdout.write(baseline.stdout);
for (const [name, before, after, expected] of variants) {
  assert.equal(source.split(before).length, 2, `Review mutation target: ${name}`);
  const broken = check(source.replace(before, after));
  assert.equal(broken.status, 1, `${name} did not fail: ${broken.stdout}${broken.stderr}`);
  assert.match(broken.stderr, expected);
  process.stdout.write(`${name}: caught\n${broken.stderr}`);
}
assert.deepEqual(await readFile(sourceUrl), original);
const final = check();
assert.equal(final.status, 0, final.stderr);
process.stdout.write(final.stdout);
