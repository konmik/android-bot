import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync, writeFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { redact, requireModel, savedModel } from "../../scripts/runtime/environment/models.mjs";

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
  assert.throws(() => requireModel(runtime, { provider: "other", modelId: "shared-name" }), /authenticated provider/);
  models = [];
  assert.throws(() => requireModel(runtime, { provider: "openai", modelId: "shared-name" }), /authenticated provider/);
  assert.throws(() => requireModel(runtime, null), /authenticated provider/);
});

test("default model preserves both the provider and model identity", () => {
  const directory = mkdtempSync(join(tmpdir(), "provider-models-"));
  try {
    assert.equal(savedModel(directory), null);
    const model = { provider: "openai", modelId: "model" };
    writeFileSync(join(directory, "default-model.json"), JSON.stringify(model));
    assert.deepEqual(savedModel(directory), model);
  } finally { rmSync(directory, { recursive: true }); }
});
