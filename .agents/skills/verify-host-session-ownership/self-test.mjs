import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const sourceUrl = new URL("../../../scripts/runtime/environment/host.mjs", import.meta.url);
const checker = fileURLToPath(new URL("./check.mjs", import.meta.url));
const original = await readFile(sourceUrl);
const source = original.toString("utf8");
const variants = [
  ["duplicate opens", " || sessions.has(sessionId)", "", /FAIL: Two live sessions own conversation/],
  ["settings open bypasses reservation", " || sessions.has(sessionId)", " || (!command.settings && sessions.has(sessionId))", /FAIL: Two live sessions own conversation[\s\S]*open settings session/],
  ["release before close completes", "if (entry) closeSession(entry);", "if (entry) { sessions.delete(sessionId); closeSession(entry); }", /FAIL: Two live sessions own conversation/],
  ["open after shutdown", 'if (closing) throw new Error("The agent host is closing.");', "", /FAIL: Session \d+ started after host shutdown[\s\S]*host\.close\(\) runs/],
  ["commands after close", 'if (!entry || entry.phase !== "running") throw new Error("The session is closed.");', 'if (!entry) throw new Error("The session is closed.");', /FAIL: Commands reached closing session/],
  ["duplicate close requests", 'const closeSession = entry => {\n      if (entry.phase !== "running") return;', 'const closeSession = entry => {\n      if (false) return;', /FAIL: Session \d+ received duplicate close requests/],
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
