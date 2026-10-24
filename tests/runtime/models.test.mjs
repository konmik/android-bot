import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync, writeFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { defaultModel, redact, rememberAuthResponse, requireModel, setDefaultModel } from "../../scripts/runtime/environment/models.mjs";

test("rejected authentication responses remain redacted in detailed provider errors", () => {
  rememberAuthResponse("transient-rejected-key");
  rememberAuthResponse("http://localhost/callback?code=callback%2Fsecret&state=callback-state#access_token=fragment-secret");
  const output = JSON.parse(redact({
    error: "Provider rejected transient-rejected-key",
    refreshError: "Could not refresh callback/secret",
    selectionError: "Could not use callback%2Fsecret",
    message: "Rejected callback-state and fragment-secret",
  }));
  assert.equal(output.error, "Provider rejected [redacted]");
  assert.equal(output.refreshError, "Could not refresh [redacted]");
  assert.equal(output.selectionError, "Could not use [redacted]");
  assert.equal(output.message, "Rejected [redacted] and [redacted]");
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
