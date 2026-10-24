import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync, writeFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { AuthenticationAttempt, defaultModel, redact, requireModel, setDefaultModel } from "../../scripts/runtime/environment/models.mjs";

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

test("a model can be selected only while its provider makes it available", () => {
  let models = [{ provider: "openai", id: "shared-name" }];
  const runtime = { getAvailableSnapshot: () => models };
  assert.doesNotThrow(() => requireModel(runtime, { provider: "openai", modelId: "shared-name" }));
  assert.throws(() => requireModel(runtime, { provider: "other", modelId: "shared-name" }), /available model/);
  models = [];
  assert.throws(() => requireModel(runtime, { provider: "openai", modelId: "shared-name" }), /available model/);
  assert.throws(() => requireModel(runtime, null), /available model/);
});

test("default selection uses Pi effective settings and waits for persistence", async () => {
  let saved = {};
  let flushed = false;
  const settings = {
    getDefaultProvider: () => saved.defaultProvider,
    getDefaultModel: () => saved.defaultModel,
    reload: async () => {},
    setDefaultModelAndProvider: (provider, model) => { saved = { defaultProvider: provider, defaultModel: model }; },
    flush: async () => { flushed = true; },
    drainErrors: () => [],
  };
  assert.equal(defaultModel(settings), null);
  const model = { provider: "openai", modelId: "model" };
  await setDefaultModel(settings, model);
  assert.equal(flushed, true);
  assert.deepEqual(defaultModel(settings), model);
});

test("Pi settings write errors do not report a successful default selection", async () => {
  const settings = {
    reload: async () => {},
    setDefaultModelAndProvider: () => {},
    flush: async () => {},
    drainErrors: () => [new Error("private storage path")],
  };
  await assert.rejects(setDefaultModel(settings, { provider: "openai", modelId: "model" }), error =>
    error.message === "Could not save Pi model settings.");
});
