import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync, writeFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { AuthenticationAttempt, defaultModel, initializeDefaultModel, redact, flushSettings } from "../../scripts/runtime/environment/models.mjs";

async function answer(attempt, type, id, value) {
  const request = { type, message: "Provider prompt", ...(type === "select" ? { options: [{ id: value, label: value }] } : {}) };
  const response = attempt.request(request, id, () => {});
  attempt.respond(id, value);
  assert.equal(await response, value);
}

test("public authentication choices and AWS profile names preserve native instructions", async () => {
  const attempt = new AuthenticationAttempt();
  await answer(attempt, "select", "1", "browser");
  await answer(attempt, "text", "2", "a");
  const event = { name: "Amazon Bedrock", instructions: "Continue in your browser.", message: "Enter AWS profile name" };
  assert.deepEqual(JSON.parse(attempt.redact(event)), event);
  attempt.finish();
});

test("rejected authentication responses remain redacted through the final error", async () => {
  const attempt = new AuthenticationAttempt();
  await answer(attempt, "secret", "1", "transient-rejected-key");
  await answer(attempt, "manual_code", "2", "http://localhost/callback?code=callback%2Fsecret&state=callback-state#access_token=fragment-secret");
  const output = JSON.parse(attempt.redact({
    error: "Provider rejected transient-rejected-key",
    refreshError: "Could not refresh callback/secret",
    selectionError: "Could not use callback%2Fsecret",
    message: "Rejected callback-state and fragment-secret",
  }));
  assert.equal(output.error, "Provider rejected [redacted]");
  assert.equal(output.refreshError, "Could not refresh [redacted]");
  assert.equal(output.selectionError, "Could not use [redacted]");
  assert.equal(output.message, "Rejected [redacted] and [redacted]");
  attempt.finish();
  assert.equal(JSON.parse(attempt.redact({ message: "transient-rejected-key" })).message, "transient-rejected-key");
});

test("completed authentication does not carry transient responses into later attempts", async () => {
  const attempt = new AuthenticationAttempt();
  await answer(attempt, "secret", "1", "browser");
  assert.equal(JSON.parse(attempt.redact({ message: "Saved browser" })).message, "Saved [redacted]");
  attempt.finish();
  const next = new AuthenticationAttempt();
  await answer(next, "select", "2", "browser");
  assert.equal(JSON.parse(next.redact({ instructions: "Continue in your browser." })).instructions, "Continue in your browser.");
  next.finish();
});

test("cancelled authentication keeps secrets until its final response and then releases them", async () => {
  const attempt = new AuthenticationAttempt();
  await answer(attempt, "secret", "1", "cancelled-key");
  const events = [];
  const pending = attempt.request({ type: "manual_code", message: "Enter the code" }, "2", event => events.push(event));
  const cancelled = assert.rejects(pending, /Authentication cancelled/);
  attempt.controller.abort();
  await cancelled;
  assert.equal(events.at(-1).type, "auth_prompt_closed");
  assert.equal(JSON.parse(attempt.redact({ error: "Cancelled cancelled-key" })).error, "Cancelled [redacted]");
  attempt.finish();
  assert.equal(JSON.parse(attempt.redact({ message: "cancelled-key" })).message, "cancelled-key");
});

test("stored credentials do not rewrite public provider metadata", () => {
  const directory = mkdtempSync(join(tmpdir(), "provider-metadata-"));
  try {
    writeFileSync(join(directory, "auth.json"), JSON.stringify({ bedrock: { type: "api_key", key: "a" } }));
    const output = JSON.parse(redact({ name: "Amazon Bedrock", status: "AWS profile a", error: "Rejected a" }, directory));
    assert.equal(output.name, "Amazon Bedrock");
    assert.equal(output.status, "AWS profile a");
    assert.equal(output.error, "Rejected [redacted]");
  } finally { rmSync(directory, { recursive: true }); }
});

test("provider API keys, OAuth tokens and secret environment values never reach events", () => {
  const directory = mkdtempSync(join(tmpdir(), "provider-models-"));
  try {
    writeFileSync(join(directory, "auth.json"), JSON.stringify({
      openai: { type: "api_key", key: "e" },
      copilot: { type: "oauth", access: "private-access", refresh: "private-refresh", availableModelIds: ["gpt-model"], enterpriseUrl: "https://github.example.com" },
      cloud: { type: "api_key", env: { CLOUD_API_TOKEN: "private-cloud-token", ACCOUNT_ID: "account-id" } },
    }));
    const output = JSON.parse(redact({
      type: "response", error: "e private-access private-refresh private-cloud-token",
      content: "private-access", messages: [{ content: [{ type: "text", text: "private-refresh" }] }],
      models: [{ modelId: "gpt-model" }], provider: "copilot", account: "account-id",
    }, directory));
    assert.equal(output.error.includes("private-access"), false);
    assert.equal(output.error.includes("private-refresh"), false);
    assert.equal(output.error.includes("private-cloud-token"), false);
    assert.equal(output.type, "response");
    assert.equal(output.content, "[redacted]");
    assert.equal(output.messages[0].content[0].text, "[redacted]");
    assert.equal(output.models[0].modelId, "gpt-model");
    assert.equal(output.provider, "copilot");
    assert.equal(output.account, "account-id");
  } finally { rmSync(directory, { recursive: true }); }
});

test("effective default has no value without both Pi settings fields", () => {
  assert.equal(defaultModel({ getDefaultProvider: () => "openai", getDefaultModel: () => undefined }), null);
  assert.deepEqual(defaultModel({ getDefaultProvider: () => "openai", getDefaultModel: () => "model" }), { provider: "openai", modelId: "model" });
});

test("startup without a development key leaves model selection to the user", async () => {
  const previous = process.env.DEEPSEEK_API_KEY;
  delete process.env.DEEPSEEK_API_KEY;
  try {
    await initializeDefaultModel();
  } finally {
    if (previous !== undefined) process.env.DEEPSEEK_API_KEY = previous;
  }
});

test("settings completion waits for Pi persistence", async () => {
  let finish;
  let complete = false;
  const writing = flushSettings({ flush: () => new Promise(resolve => { finish = resolve; }), drainErrors: () => [] }).then(() => { complete = true; });
  await Promise.resolve();
  assert.equal(complete, false);
  finish();
  await writing;
  assert.equal(complete, true);
});

test("Pi settings write errors do not report successful selection", async () => {
  await assert.rejects(flushSettings({ flush: async () => {}, drainErrors: () => [new Error("private storage path")] }), error =>
    error.message === "Could not save Pi model settings.");
});

test("native activity messages redact retry credentials and preserve ordinary status", () => {
  const directory = mkdtempSync(join(tmpdir(), "pi-status-"));
  try {
    writeFileSync(join(directory, "auth.json"), JSON.stringify({ openai: { type: "api_key", key: "private-status-key" } }));
    assert.equal(JSON.parse(redact({ data: { activityMessage: "Retrying (attempt 2): Rejected private-status-key" } }, directory)).data.activityMessage, "Retrying (attempt 2): Rejected [redacted]");
    assert.equal(JSON.parse(redact({ data: { activityMessage: "Running bash... (esc to abort)" } }, directory)).data.activityMessage, "Running bash... (esc to abort)");
  } finally { rmSync(directory, { recursive: true }); }
});
