import { test, mock } from "node:test";
import assert from "node:assert/strict";
import { defaultModel, initializeDefaultModel, flushSettings, modelThinkingLevel, setDefaultModel } from "../../scripts/runtime/environment/models.mjs";
import { AuthenticationAttempt, createEventRedactor, redact } from "../../scripts/runtime/environment/redact.mjs";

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

test("stored credentials do not rewrite public provider metadata", async () => {
    const runtime = {
      listCredentials: mock.fn(async () => [{ providerId: "bedrock", type: "api_key" }]),
    };
    const redactor = await createEventRedactor(runtime, mock.fn(() => ({ type: "api_key", key: "a" })));
    const output = JSON.parse(redactor.serialize({ name: "Amazon Bedrock", status: "AWS profile a", error: "Rejected a" }));
    assert.equal(output.name, "Amazon Bedrock");
    assert.equal(output.status, "AWS profile a");
    assert.equal(output.error, "Rejected [redacted]");
});

test("provider API keys, OAuth tokens and secret environment values never reach events", async () => {
    const credentials = {
      openai: { type: "api_key", key: "e" },
      copilot: { type: "oauth", access: "private-access", refresh: "private-refresh", availableModelIds: ["gpt-model"], enterpriseUrl: "https://github.example.com" },
      cloud: { env: { CLOUD_API_TOKEN: "private-cloud-token", ACCOUNT_ID: "account-id" } },
    };
    const runtime = {
      listCredentials: mock.fn(async () => Object.keys(credentials).map(providerId => ({ providerId }))),
    };
    const redactor = await createEventRedactor(runtime, mock.fn(providerId => credentials[providerId]));
    const output = JSON.parse(redactor.serialize({
      type: "response", error: "e private-access private-refresh private-cloud-token",
      content: "private-access", messages: [{ content: [{ type: "text", text: "private-refresh" }] }],
      models: [{ modelId: "gpt-model" }], provider: "copilot", account: "account-id",
    }));
    assert.equal(output.error.includes("private-access"), false);
    assert.equal(output.error.includes("private-refresh"), false);
    assert.equal(output.error.includes("private-cloud-token"), false);
    assert.equal(output.type, "response");
    assert.equal(output.content, "[redacted]");
    assert.equal(output.messages[0].content[0].text, "[redacted]");
    assert.equal(output.models[0].modelId, "gpt-model");
    assert.equal(output.provider, "copilot");
    assert.equal(output.account, "account-id");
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

test("development startup preserves a saved default without choosing another model", async t => {
  const previous = process.env.DEEPSEEK_API_KEY;
  process.env.DEEPSEEK_API_KEY = "development-key";
  t.after(() => {
    if (previous === undefined) delete process.env.DEEPSEEK_API_KEY;
    else process.env.DEEPSEEK_API_KEY = previous;
  });
  const settings = { getGlobalSettings: mock.fn(() => ({ defaultProvider: "native", defaultModel: "chosen" })) };
  const runtime = { getAvailableSnapshot: mock.fn() };
  await initializeDefaultModel(settings, runtime);
  assert.equal(runtime.getAvailableSnapshot.mock.callCount(), 0);
});

test("development startup persists the available DeepSeek model through public settings", async t => {
  const previous = process.env.DEEPSEEK_API_KEY;
  process.env.DEEPSEEK_API_KEY = "development-key";
  t.after(() => {
    if (previous === undefined) delete process.env.DEEPSEEK_API_KEY;
    else process.env.DEEPSEEK_API_KEY = previous;
  });
  const model = { provider: "deepseek", id: "image-model" };
  const settings = {
    getGlobalSettings: mock.fn(() => ({})),
    getDefaultProvider: mock.fn(),
    getDefaultModel: mock.fn(),
    reload: mock.fn(async () => {}),
    setDefaultModelAndProvider: mock.fn(),
    getModelThinkingLevel: mock.fn(),
    getDefaultThinkingLevel: mock.fn(),
    setModelThinkingLevel: mock.fn(),
    flush: mock.fn(async () => {}),
    drainErrors: mock.fn(() => []),
  };
  const runtime = { getAvailableSnapshot: mock.fn(() => [model]), getModel: mock.fn(() => model) };
  const thinking = { getSupportedThinkingLevels: mock.fn(() => ["off"]), clampThinkingLevel: mock.fn(() => "off") };
  await initializeDefaultModel(settings, runtime, thinking);
  assert.deepEqual(settings.setDefaultModelAndProvider.mock.calls[0].arguments, ["deepseek", "image-model"]);
  assert.equal(settings.flush.mock.callCount(), 1);
});

test("credential rotation is redacted on the next event without an explicit refresh", async () => {
  let key = "original-secret";
  const runtime = {
    listCredentials: mock.fn(async () => [{ providerId: "provider", type: "api_key" }]),
  };
  const redactor = await createEventRedactor(runtime, mock.fn(() => ({ type: "api_key", key })));
  key = "rotated-secret";
  assert.equal(JSON.parse(redactor.serialize({ error: "original-secret rotated-secret" })).error, "[redacted] [redacted]");
  assert.equal(runtime.listCredentials.mock.callCount(), 1);
});

test("automatic OAuth token rotation never resolves authentication during event serialization", async () => {
  let credential = { type: "oauth", access: "original-access", refresh: "original-refresh" };
  const runtime = {
    listCredentials: mock.fn(async () => [{ providerId: "provider", type: "oauth" }]),
    getAuth: mock.fn(),
  };
  const readCredential = mock.fn(() => credential);
  const redactor = await createEventRedactor(runtime, readCredential);
  credential = { type: "oauth", access: "new-access", refresh: "new-refresh" };
  const event = { error: "original-access original-refresh new-access new-refresh" };
  assert.equal(JSON.parse(redactor.serialize(event)).error, "[redacted] [redacted] [redacted] [redacted]");
  assert.equal(runtime.listCredentials.mock.callCount(), 1);
  assert.equal(runtime.getAuth.mock.callCount(), 0);
  assert.equal(readCredential.mock.callCount(), 2);
});

test("credential reads failing after initialization expose only the public redaction error", async () => {
  const runtime = { listCredentials: mock.fn(async () => [{ providerId: "provider", type: "oauth" }]) };
  const readCredential = mock.fn(() => ({ type: "oauth", access: "old-token" }));
  const redactor = await createEventRedactor(runtime, readCredential);
  readCredential.mock.mockImplementation(() => { throw new Error("new-private-token"); });
  assert.throws(() => redactor.serialize({ error: "new-private-token" }), { message: "Could not load credential redaction." });
});

test("environment credentials join the snapshot without resolving or refreshing provider authentication", async t => {
  const previous = process.env.PROVIDER_API_TOKEN;
  process.env.PROVIDER_API_TOKEN = "environment-token";
  t.after(() => {
    if (previous === undefined) delete process.env.PROVIDER_API_TOKEN;
    else process.env.PROVIDER_API_TOKEN = previous;
  });
  const runtime = {
    listCredentials: mock.fn(async () => []),
    getAuth: mock.fn(),
  };
  const redactor = await createEventRedactor(runtime, mock.fn());
  assert.equal(JSON.parse(redactor.serialize({ error: "environment-token" })).error, "[redacted]");
  assert.equal(runtime.getAuth.mock.callCount(), 0);
});

test("public credential read failures do not expose their underlying error", async () => {
  const runtime = { listCredentials: mock.fn(async () => { throw new Error("private-credential"); }) };
  await assert.rejects(createEventRedactor(runtime), { message: "Could not load credential redaction." });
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
  await assert.rejects(flushSettings({ flush: async () => {}, drainErrors: () => [new Error("private storage path")], reload: mock.fn(async () => {}) }), error =>
    error.message === "Could not save model settings.");
});

test("conversation startup uses the model preference before the global effort and clamps through Pi", () => {
  const model = { provider: "provider", id: "model" };
  const settings = { getModelThinkingLevel: mock.fn(() => "max"), getDefaultThinkingLevel: mock.fn(() => "low") };
  const thinking = { clampThinkingLevel: mock.fn(() => "high") };
  assert.equal(modelThinkingLevel(settings, model, thinking), "high");
  assert.deepEqual(thinking.clampThinkingLevel.mock.calls[0].arguments, [model, "max"]);
  settings.getModelThinkingLevel.mock.mockImplementation(() => undefined);
  modelThinkingLevel(settings, model, thinking);
  assert.deepEqual(thinking.clampThinkingLevel.mock.calls[1].arguments, [model, "low"]);
  settings.getDefaultThinkingLevel.mock.mockImplementation(() => undefined);
  modelThinkingLevel(settings, model, thinking);
  assert.deepEqual(thinking.clampThinkingLevel.mock.calls[2].arguments, [model, "off"]);
});

function partialModelSelection(savedAfterFailure, previousLevel) {
  const models = [{ provider: "native", id: "first" }, { provider: "native", id: "second" }];
  let persisted = { provider: "native", modelId: "first", levels: { first: "low", ...(previousLevel === undefined ? {} : { second: previousLevel }) } };
  let loaded = structuredClone(persisted);
  let failed = false;
  let errors = [];
  const settings = {
    reload: mock.fn(async () => { loaded = structuredClone(persisted); }),
    getDefaultProvider: mock.fn(() => loaded.provider),
    getDefaultModel: mock.fn(() => loaded.modelId),
    getDefaultThinkingLevel: mock.fn(() => "off"),
    getModelThinkingLevel: mock.fn((provider, modelId) => loaded.levels[modelId]),
    setModelThinkingLevel: mock.fn((provider, modelId, level) => { loaded.levels[modelId] = level; }),
    removeModelThinkingLevel: mock.fn((provider, modelId) => { delete loaded.levels[modelId]; }),
    setDefaultModelAndProvider: mock.fn((provider, modelId) => { loaded.provider = provider; loaded.modelId = modelId; }),
    flush: mock.fn(async () => {
      if (!failed) {
        persisted = structuredClone(savedAfterFailure);
        errors = [new Error("Write rejected")];
        failed = true;
      } else persisted = structuredClone(loaded);
    }),
    drainErrors: mock.fn(() => { const result = errors; errors = []; return result; }),
  };
  const runtime = {
    getAvailableSnapshot: mock.fn(() => models),
    getModel: mock.fn((provider, modelId) => models.find(model => model.provider === provider && model.id === modelId)),
  };
  const thinking = {
    getSupportedThinkingLevels: mock.fn(() => ["low", "high"]),
    clampThinkingLevel: mock.fn((model, level) => model.id === "second" ? "high" : level),
  };
  return { settings, runtime, thinking, persisted: () => persisted };
}

test("model selection succeeds when a later write persisted both requested settings", async () => {
  const fixture = partialModelSelection({ provider: "native", modelId: "second", levels: { first: "low", second: "high" } });
  await setDefaultModel(fixture.settings, fixture.runtime, { provider: "native", modelId: "second" }, fixture.thinking);
  assert.equal(fixture.persisted().modelId, "second");
  assert.equal(fixture.persisted().levels.second, "high");
  assert.equal(fixture.settings.removeModelThinkingLevel.mock.callCount(), 0);
  assert.equal(fixture.settings.flush.mock.callCount(), 1);
});

test("failed model selection removes a newly persisted target effort", async () => {
  const fixture = partialModelSelection({ provider: "native", modelId: "first", levels: { first: "low", second: "high" } });
  await assert.rejects(setDefaultModel(fixture.settings, fixture.runtime, { provider: "native", modelId: "second" }, fixture.thinking), { message: "Could not save model settings." });
  assert.equal(fixture.persisted().modelId, "first");
  assert.equal(fixture.persisted().levels.second, undefined);
});

test("failed model selection restores the target's previous saved effort", async () => {
  const fixture = partialModelSelection({ provider: "native", modelId: "first", levels: { first: "low", second: "high" } }, "medium");
  await assert.rejects(setDefaultModel(fixture.settings, fixture.runtime, { provider: "native", modelId: "second" }, fixture.thinking), { message: "Could not save model settings." });
  assert.equal(fixture.persisted().modelId, "first");
  assert.equal(fixture.persisted().levels.second, "medium");
});

test("failed model selection skips compensation when the target effort was not persisted", async () => {
  const fixture = partialModelSelection({ provider: "native", modelId: "first", levels: { first: "low" } });
  await assert.rejects(setDefaultModel(fixture.settings, fixture.runtime, { provider: "native", modelId: "second" }, fixture.thinking), { message: "Could not save model settings." });
  assert.equal(fixture.settings.flush.mock.callCount(), 1);
  assert.equal(fixture.settings.removeModelThinkingLevel.mock.callCount(), 0);
});

test("native activity messages redact retry credentials and preserve ordinary status", () => {
    assert.equal(JSON.parse(redact({ data: { activityMessage: "Retrying (attempt 2): Rejected private-status-key" } }, ["private-status-key"])).data.activityMessage, "Retrying (attempt 2): Rejected [redacted]");
    assert.equal(JSON.parse(redact({ data: { activityMessage: "Running bash..." } }, ["private-status-key"])).data.activityMessage, "Running bash...");
});
