import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import test from "node:test";

const root = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
const script = join(root, "agent/.agents/skills/web-search/scripts/search.sh");
const bash = process.platform === "win32" ? "C:/Program Files/Git/bin/bash.exe" : "bash";
const key = "test-search-key";

test("web search Bash command", async t => {
  const directory = await mkdtemp(join(tmpdir(), "app-web-search-"));
  const loader = join(directory, "fetch.mjs");
  await writeFile(loader, `
import assert from "node:assert/strict";
globalThis.fetch = async (url, options) => {
  assert.equal(url, "https://api.deepseek.com/v1/tools/search");
  assert.equal(options.method, "POST");
  assert.deepEqual(options.headers, { Authorization: "Bearer " + process.env.SEARCH_TEST_EXPECTED_KEY, "Content-Type": "application/json" });
  assert.deepEqual(JSON.parse(options.body), { query: process.env.SEARCH_TEST_QUERY, count: 5 });
  assert.ok(options.signal instanceof AbortSignal);
  assert.equal(options.redirect, "error");
  const fixture = JSON.parse(process.env.SEARCH_TEST_FIXTURE);
  if (fixture.throw) throw new Error("test-search-key secret server body");
  return { ok: fixture.status === 200, status: fixture.status, json: async () => fixture.body };
};
`);
  const run = (args, fixture = { status: 200, body: { results: [] } }, apiKey = key, expectedKey = key) => spawnSync(bash, [script, ...args], {
    encoding: "utf8",
    timeout: 10000,
    env: {
      ...process.env,
      DEEPSEEK_API_KEY: apiKey,
      PI_CODING_AGENT_DIR: directory,
      SEARCH_TEST_EXPECTED_KEY: expectedKey,
      NODE_OPTIONS: `--import=${pathToFileURL(loader).href}`,
      SEARCH_TEST_QUERY: args[0] ?? "",
      SEARCH_TEST_FIXTURE: JSON.stringify(fixture),
    },
  });
  const failed = (result, message) => {
    assert.equal(result.status, 1, result.stderr);
    assert.equal(result.stdout, "");
    assert.match(result.stderr, message);
    assert.ok(!result.stderr.includes(key));
    assert.ok(!result.stderr.includes("secret server body"));
  };
  try {
    await t.test("quotes and Unicode survive and results exclude full content", () => {
      const result = run(['DeepSeek "search" 日本語 😀 $(echo injected)'], {
        status: 200,
        body: { results: [{ title: "A source", url: "https://example.com", summary: "s".repeat(1000), content: "large full content", snippet: "duplicate" }], request_id: "unused" },
      });
      assert.equal(result.status, 0, result.stderr);
      assert.equal(result.stderr, "");
      assert.deepEqual(JSON.parse(result.stdout), [{ title: "A source", url: "https://example.com", summary: "s".repeat(800) }]);
      assert.ok(!result.stdout.includes(key));
    });
    await t.test("empty results succeed", () => {
      const result = run(["nothing"]);
      assert.equal(result.status, 0, result.stderr);
      assert.deepEqual(JSON.parse(result.stdout), []);
    });
    await t.test("five results bound output", () => {
      const result = run(["many"], { status: 200, body: { results: Array.from({ length: 8 }, () => ({ title: "title", url: "https://example.com", summary: "summary" })) } });
      assert.equal(result.status, 0, result.stderr);
      assert.equal(JSON.parse(result.stdout).length, 5);
    });
    await t.test("128 Unicode characters are accepted", () => {
      const result = run(["😀".repeat(128)]);
      assert.equal(result.status, 0, result.stderr);
    });
    await t.test("invalid arguments fail before a request", () => {
      for (const args of [[], [""], ["  "], ["😀".repeat(129)], ["one", "two"]]) {
        failed(run(args), /Usage:/);
      }
    });
    await t.test("missing key fails before a request", () => {
      failed(run(["query"], undefined, ""), /DEEPSEEK_API_KEY is required/);
    });
    await t.test("provider errors report status without the body", () => {
      failed(run(["query"], { status: 401, body: { error: `${key} secret server body` } }), /HTTP 401/);
    });
    await t.test("network failures conceal exception details", () => {
      failed(run(["query"], { throw: true }), /Check the network/);
    });
    await t.test("malformed provider results fail", () => {
      for (const body of [{}, { results: [{}] }, { results: [{ title: "title", url: "url", summary: null }] }]) {
        failed(run(["query"], { status: 200, body }), /invalid results/);
      }
    });
    await t.test("saved key overrides environment and is reread on each invocation", async () => {
      for (const saved of ["saved-key-one", "saved-key-two"]) {
        await writeFile(join(directory, "auth.json"), JSON.stringify({ deepseek: { type: "api_key", key: saved } }));
        const result = run(["query"], undefined, key, saved);
        assert.equal(result.status, 0, result.stderr);
      }
    });
    await t.test("other provider credentials retain the environment fallback", async () => {
      await writeFile(join(directory, "auth.json"), JSON.stringify({ other: { type: "api_key", key: "other-key" } }));
      assert.equal(run(["query"]).status, 0);
    });
    await t.test("malformed saved credentials fail without exposing or executing them", async () => {
      for (const content of ["not json", "null", "[]", ...["!echo secret", "$SECRET", "has space", ""].map(saved => JSON.stringify({ deepseek: { type: "api_key", key: saved } }))]) {
        await writeFile(join(directory, "auth.json"), content);
        failed(run(["query"]), /saved/);
      }
    });
  } finally {
    await rm(directory, { recursive: true, force: true });
  }
});
