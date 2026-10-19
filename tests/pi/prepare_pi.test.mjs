import assert from "node:assert/strict";
import { spawn, spawnSync } from "node:child_process";
import { cp, mkdir, mkdtemp } from "node:fs/promises";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

test("a clean checkout bundles pi-durable and opens a session without an API key", { timeout: 120000 }, async () => {
  const root = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
  const feature = join(root, "scripts/pi");
  const buildDirectory = join(root, "androidApp/build");
  await mkdir(buildDirectory, { recursive: true });
  const checkout = await mkdtemp(join(buildDirectory, "pi-packaging-test-"));
  const copiedFeature = join(checkout, "scripts/pi");
  await mkdir(copiedFeature, { recursive: true });
  for (const file of ["prepare_pi.mjs", "source.json"]) await cp(join(feature, file), join(copiedFeature, file));
  await cp(join(feature, "skills"), join(copiedFeature, "skills"), { recursive: true });
  const environment = { ...process.env };
  delete environment.DEEPSEEK_API_KEY;
  delete environment.DEEPSEEK_API_DEV_KEY;
  const build = spawnSync(process.execPath, [join(copiedFeature, "prepare_pi.mjs")], {
    cwd: checkout,
    env: environment,
    encoding: "utf8",
    timeout: 90000,
  });
  assert.equal(build.status, 0, build.stderr);
  const runtime = join(checkout, "androidApp/build/generated/pi-runtime/assets/pi-runtime/pi");
  const state = join(checkout, "session");
  await mkdir(state);
  environment.PI_PACKAGE_DIR = runtime;
  environment.PI_CODING_AGENT_DIR = state;
  environment.HOME = state;
  const child = spawn(process.execPath, [
    join(runtime, "dist/bundle/rpc-entry.js"),
    "--provider", "deepseek", "--model", "deepseek-chat",
    "--no-extensions", "--no-mcp", "--no-skills", "--no-prompt-templates", "--no-context-files",
    "--skill", join(runtime, "skills/web-search"),
    "--session-dir", state,
  ], { cwd: state, env: environment });
  let buffer = "";
  let errors = "";
  const responses = new Map();
  try {
    await new Promise((accept, reject) => {
      const timeout = setTimeout(() => reject(new Error("pi-durable did not open its session")), 15000);
      child.once("error", error => { clearTimeout(timeout); reject(error); });
      child.once("exit", code => { clearTimeout(timeout); reject(new Error(`pi-durable exited with ${code}. ${errors}`)); });
      child.stderr.on("data", chunk => { errors += chunk; });
      child.stdout.on("data", chunk => {
        buffer += chunk;
        let end;
        while ((end = buffer.indexOf("\n")) >= 0) {
          const line = buffer.slice(0, end);
          buffer = buffer.slice(end + 1);
          if (!line) continue;
          try {
            const event = JSON.parse(line);
            if (event.type === "response") responses.set(event.id, event);
          } catch (error) {
            clearTimeout(timeout);
            reject(error);
          }
        }
        if (responses.has("state") && responses.has("history") && responses.has("commands")) { clearTimeout(timeout); accept(); }
      });
      for (const [id, type] of [["state", "get_state"], ["history", "get_messages"], ["commands", "get_commands"]]) {
        child.stdin.write(`${JSON.stringify({ id, type })}\n`);
      }
    });
    assert.equal(responses.get("state").success, true);
    assert.ok(responses.get("state").data.sessionId);
    assert.equal(responses.get("history").success, true);
    assert.deepEqual(responses.get("history").data.messages, []);
    assert.equal(responses.get("commands").success, true);
    assert.ok(responses.get("commands").data.commands.some(command => command.source === "skill" && command.name === "skill:web-search"));
  } finally {
    child.kill();
  }
});
