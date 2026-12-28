import { test, mock } from "node:test";
import assert from "node:assert/strict";
import { registerHooks } from "node:module";
import { mkdtemp, mkdir, writeFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { pathToFileURL } from "node:url";
import { createSettingsSession } from "../../agent/settings.mjs";

function deferred() {
  let resolve;
  const promise = new Promise(done => { resolve = done; });
  return { promise, resolve };
}

async function fixture() {
  const directory = await mkdtemp(join(tmpdir(), "settings-catalog-"));
  const previous = process.env.PI_DURABLE_SOURCE;
  const state = {
    calls: [],
    creations: 0,
    savedModel: "first",
    model: "first",
    reload: async () => {},
    refresh: async () => {},
    login: async () => {},
    logout: async () => { state.configured = false; },
    provider: { id: "native", name: "Native" },
    efforts: new Map(),
    savedEfforts: new Map(),
    clampedLevels: new Map(),
    writeError: false,
  };
  const models = [{ provider: "native", id: "first", name: "First model", input: ["text", "image"] }, { provider: "native", id: "second", name: "Second model", input: ["text", "image"] }];
  state.models = models;
  state.thinking = {
    getSupportedThinkingLevels: mock.fn(model => model.supportedLevels ?? ["off", "low", "medium", "high", "max"]),
    clampThinkingLevel: mock.fn((model, level) => state.clampedLevels.get(`${model.id}/${level}`) ?? level),
  };
  state.runtime = {
    async refresh(options) {
      state.calls.push(options);
      await state.refresh(options);
      return { errors: new Map(), aborted: false };
    },
    getAvailableSnapshot: () => models,
    getModels: () => models,
    getModel: (provider, id) => models.find(model => model.provider === provider && model.id === id),
    getAvailable: async () => models,
    getProviders: () => [state.registeredProvider ?? state.provider],
    getProvider: () => state.registeredProvider ?? state.provider,
    getProviderAuthStatus: () => ({ configured: state.configured ?? true }),
    registerNativeProvider: provider => { state.registeredProvider = provider; },
    unregisterProvider: () => { state.registeredProvider = undefined; },
    isUsingOAuth: mock.fn(() => false),
    getError: () => undefined,
    listCredentials: mock.fn(async () => []),
    getAuth: mock.fn(),
    dispose: mock.fn(async () => {}),
    login: (provider, method, options) => state.login(options, provider, method),
    logout: provider => state.logout(provider),
  };
  state.settings = {
    getDefaultProvider: () => "native",
    getDefaultModel: () => state.model,
    getEnabledModels: () => [],
    getGlobalSettings: mock.fn(() => ({ defaultProvider: "native", defaultModel: state.model })),
    setDefaultModelAndProvider: mock.fn((provider, modelId) => { state.model = modelId; }),
    getModelThinkingLevel: mock.fn((provider, modelId) => state.efforts.get(`${provider}/${modelId}`)),
    setModelThinkingLevel: mock.fn((provider, modelId, level) => { state.efforts.set(`${provider}/${modelId}`, level); }),
    getDefaultThinkingLevel: mock.fn(() => "off"),
    async reload() { await state.reload(); state.model = state.savedModel; state.efforts = new Map(state.savedEfforts); },
    flush: mock.fn(async () => {
      if (!state.writeError) { state.savedModel = state.model; state.savedEfforts = new Map(state.efforts); }
    }),
    drainErrors: mock.fn(() => state.writeError ? [new Error("Disk full")] : []),
  };
  state.settingsFor = () => state.settings;
  globalThis[Symbol.for("com.zoffl.android.bot.settings-catalog-test")] = state;
  const prefix = 'const state = globalThis[Symbol.for("com.zoffl.android.bot.settings-catalog-test")];\n';
  const modules = {
    "index.mjs": prefix + "export class ModelRuntime { static async create(options) { state.creations++; if (options.refreshOnCreate !== false) await state.runtime.refresh({ allowNetwork: false }); return state.runtime; } } export class SettingsManager { static create(cwd) { return state.settingsFor(cwd); } } export async function resolveModelScopeWithDiagnostics(patterns, runtime) { const models = await runtime.getAvailable(); return { scopedModels: models.filter(model => patterns.includes(model.provider + '/' + model.id)).map(model => ({ model })), diagnostics: [] }; } export function readStoredCredential() {}",
  };
  for (const [name, source] of Object.entries(modules)) {
    const path = join(directory, "packages/coding-agent/src", name);
    await mkdir(dirname(path), { recursive: true });
    await writeFile(path, source);
  }
  process.env.PI_DURABLE_SOURCE = directory;
  const hook = registerHooks({
    resolve(specifier, context, nextResolve) {
      if (specifier === "@earendil-works/pi-coding-agent") return { url: pathToFileURL(join(directory, "packages/coding-agent/src/index.mjs")).href, shortCircuit: true };
      return nextResolve(specifier, context);
    },
  });
  const api = await import("@earendil-works/pi-coding-agent");
  const events = [];
  const waiters = new Set();
  const waitFor = read => new Promise(resolve => {
    const check = () => {
      const result = read();
      if (!result) return;
      waiters.delete(check);
      resolve(result);
    };
    waiters.add(check);
    check();
  });
  let session;
  try {
    session = await createSettingsSession((event, redact) => {
      events.push(redact ? JSON.parse(redact(event)) : event);
      for (const check of waiters) check();
    }, { ...api, cwd: "/workspace", thinking: state.thinking });
  } catch (error) {
    hook.deregister();
    if (previous === undefined) delete process.env.PI_DURABLE_SOURCE;
    else process.env.PI_DURABLE_SOURCE = previous;
    delete globalThis[Symbol.for("com.zoffl.android.bot.settings-catalog-test")];
    await rm(directory, { recursive: true, force: true });
    throw error;
  }
  let sequence = 0;
  const command = (type, fields = {}) => {
    const id = fields.id ?? String(++sequence);
    void session.command({ type, id, ...fields });
    return waitFor(() => events.find(event => event.type === "response" && event.id === id));
  };
  return {
    state, events, command, waitFor,
    dispatch(type, fields = {}) { void session.command({ type, ...fields }); },
    async close() {
      try {
        await session.close();
      } finally {
        hook.deregister();
        if (previous === undefined) delete process.env.PI_DURABLE_SOURCE;
        else process.env.PI_DURABLE_SOURCE = previous;
        delete globalThis[Symbol.for("com.zoffl.android.bot.settings-catalog-test")];
        await rm(directory, { recursive: true, force: true });
      }
    },
  };
}

function projectSettings(worker) {
  const flushes = [];
  const first = { cwd: "/projects/first" };
  const second = { cwd: "/projects/second" };
  const projects = new Map([first, second].map((context, index) => {
    const model = index === 0 ? "first" : "second";
    return [context.cwd, {
      ...worker.state.settings,
      getDefaultModel: () => model,
      getEnabledModels: () => [`native/${model}`],
      reload: async () => {},
      flush: async () => { flushes.push(context.cwd); },
    }];
  }));
  worker.state.settingsFor = cwd => {
    const settings = projects.get(cwd);
    assert.ok(settings, `Unknown project ${cwd}`);
    return settings;
  };
  return { first, second, flushes };
}

test("the first catalog uses exactly one local Pi hydration", async () => {
  const worker = await fixture();
  try {
    const response = await worker.command("get_catalog");
    assert.equal(response.success, true);
    assert.equal(response.data.defaultModel.modelId, "first");
    assert.equal(worker.state.calls.length, 1);
    assert.equal(worker.state.calls[0].allowNetwork, false);
  } finally { await worker.close(); }
});

test("startup refreshes the configured provider when its saved default is missing", async () => {
  const worker = await fixture();
  const release = deferred();
  try {
    const model = worker.state.models.shift();
    worker.state.refresh = async options => {
      assert.deepEqual(options.providers, [model.provider]);
      await release.promise;
      worker.state.models.push(model);
    };

    const first = await worker.command("get_catalog");
    assert.equal(first.data.refreshing, true);
    assert.deepEqual(first.data.defaultModel, { provider: "native", modelId: "first" });
    assert.ok(!first.data.displayModels.some(item => item.modelId === model.id));

    const second = await worker.command("get_catalog");
    assert.equal(second.data.refreshing, true);
    release.resolve();
    const completed = await worker.waitFor(() => worker.events.find(event => event.type === "catalog" && !event.data.refreshing));
    assert.equal(completed.data.refreshError, null);
    assert.ok(completed.data.displayModels.some(item => item.modelId === model.id));
    assert.equal(worker.state.calls.filter(options => options.allowNetwork !== false).length, 1);
  } finally {
    release.resolve();
    await worker.close();
  }
});

test("startup waits for sign-in before refreshing a missing saved model", async () => {
  const worker = await fixture();
  try {
    worker.state.configured = false;
    worker.state.models.shift();

    const response = await worker.command("get_catalog");
    assert.equal(response.data.refreshing, undefined);
    assert.equal(worker.state.calls.filter(options => options.allowNetwork !== false).length, 0);
  } finally { await worker.close(); }
});

test("model effort exposes only Pi-supported choices and persists a supported selection", async () => {
  const worker = await fixture();
  try {
    worker.state.models[0].supportedLevels = ["low", "medium", "high"];
    worker.state.clampedLevels.set("first/off", "low");
    const initial = await worker.command("get_catalog");
    assert.deepEqual(initial.data.modelEffort, {
      model: { provider: "native", modelId: "first" }, supportedLevels: ["low", "medium", "high"], level: "low",
    });
    const selected = await worker.command("set_model_effort", { model: initial.data.defaultModel, level: "high" });
    assert.equal(selected.success, true);
    assert.equal(selected.data.modelEffort.level, "high");
    assert.equal(worker.state.savedEfforts.get("native/first"), "high");
    const fresh = await worker.command("query_catalog");
    assert.equal(fresh.data.modelEffort.level, "high");
    const rejected = await worker.command("set_model_effort", { model: initial.data.defaultModel, level: "max" });
    assert.equal(rejected.success, false);
    assert.match(rejected.error, /not supported/);
    assert.equal(worker.state.savedEfforts.get("native/first"), "high");
  } finally { await worker.close(); }
});

test("switching models trims carried effort and restores each model's saved selection", async () => {
  const worker = await fixture();
  try {
    const first = { provider: "native", modelId: "first" };
    const second = { provider: "native", modelId: "second" };
    await worker.command("set_model_effort", { model: first, level: "max" });
    worker.state.models[1].supportedLevels = ["low", "medium", "high"];
    worker.state.clampedLevels.set("second/max", "high");
    const switched = await worker.command("set_default", { model: second });
    assert.equal(switched.success, true);
    assert.equal(switched.data.modelEffort.level, "high");
    assert.equal(worker.state.savedEfforts.get("native/second"), "high");
    const restored = await worker.command("set_default", { model: first });
    assert.equal(restored.data.modelEffort.level, "max");
    const returned = await worker.command("set_default", { model: second });
    assert.equal(returned.data.modelEffort.level, "high");
    assert.ok(worker.state.thinking.clampThinkingLevel.mock.calls.some(call => call.arguments[0].id === "second" && call.arguments[1] === "max"));
  } finally { await worker.close(); }
});

test("model changes trim below the supported minimum and support off-only models", async () => {
  const worker = await fixture();
  try {
    worker.state.models[1].supportedLevels = ["medium", "high"];
    worker.state.clampedLevels.set("second/off", "medium");
    const raised = await worker.command("set_default", { model: { provider: "native", modelId: "second" } });
    assert.equal(raised.data.modelEffort.level, "medium");
    worker.state.models[0].supportedLevels = ["off"];
    worker.state.clampedLevels.set("first/medium", "off");
    const lowered = await worker.command("set_default", { model: { provider: "native", modelId: "first" } });
    assert.deepEqual(lowered.data.modelEffort.supportedLevels, ["off"]);
    assert.equal(lowered.data.modelEffort.level, "off");
  } finally { await worker.close(); }
});

test("failed effort and model writes retain the saved catalog values after another query", async () => {
  const worker = await fixture();
  try {
    const first = { provider: "native", modelId: "first" };
    await worker.command("set_model_effort", { model: first, level: "low" });
    worker.state.writeError = true;
    const failedEffort = await worker.command("set_model_effort", { model: first, level: "high" });
    assert.equal(failedEffort.success, false);
    assert.equal((await worker.command("query_catalog")).data.modelEffort.level, "low");
    const failedModel = await worker.command("set_default", { model: { provider: "native", modelId: "second" } });
    assert.equal(failedModel.success, false);
    const fresh = await worker.command("query_catalog");
    assert.deepEqual(fresh.data.defaultModel, first);
    assert.equal(fresh.data.modelEffort.level, "low");
    assert.equal(worker.state.savedEfforts.has("native/second"), false);
    worker.state.writeError = false;
    assert.equal((await worker.command("set_model_effort", { model: first, level: "high" })).data.modelEffort.level, "high");
  } finally { await worker.close(); }
});

test("provider queries project public authentication descriptors without terminal selector helpers", async () => {
  const worker = await fixture();
  try {
    const providers = [
      { id: "native", name: "Native", auth: { apiKey: { name: "API key", login: mock.fn() }, oauth: { name: "OAuth", loginLabel: "Sign in", login: mock.fn() } } },
      { id: "other", name: "Other", auth: { oauth: { name: "OAuth", login: mock.fn() } } },
    ];
    worker.state.runtime.getProviders = mock.fn(() => providers);
    worker.state.runtime.getProviderAuthStatus = mock.fn(id => id === "native" ? { configured: true, label: "Saved key", source: "stored" } : { configured: false, source: { provider: id } });
    const response = await worker.command("query_catalog", { query: { method: "api_key", providerSearch: "NATIVE" } });
    assert.equal(response.success, true);
    assert.deepEqual(response.data.providerMatches, ["native"]);
    assert.deepEqual(response.data.providers[0].methods, [
      { id: "api_key", name: "API key", status: "Saved key", interactive: true, configured: true },
      { id: "oauth", name: "Sign in", status: "Not configured", interactive: true, configured: false },
    ]);
    const oauth = await worker.command("query_catalog", { query: { method: "oauth" } });
    assert.deepEqual(oauth.data.providerMatches, ["native", "other"]);
    assert.equal(oauth.data.providers[1].status, null);
  } finally { await worker.close(); }
});

test("configured model scopes use the public resolver's asynchronous result", async () => {
  const worker = await fixture();
  try {
    worker.state.settings.getEnabledModels = () => ["native/second"];
    const response = await worker.command("get_catalog");
    assert.equal(response.success, true);
    assert.equal(response.data.scope, "scoped");
    assert.equal(response.data.hasScopes, true);
    assert.deepEqual(response.data.models.map(model => model.modelId), ["second"]);
    assert.deepEqual(response.data.displayModels.map(model => model.modelId), ["first", "second"]);
  } finally { await worker.close(); }
});

test("independent queries do not filter canonical responses or refresh events", async () => {
  const worker = await fixture();
  try {
    await worker.command("get_catalog");
    const first = await worker.command("query_catalog", { query: { modelSearch: "First" } });
    const second = await worker.command("query_catalog", { query: { modelSearch: "Second" } });
    assert.deepEqual(first.data.models.map(model => model.modelId), ["first"]);
    assert.deepEqual(second.data.models.map(model => model.modelId), ["second"]);
    const start = worker.events.length;
    const response = await worker.command("refresh_catalog");
    assert.deepEqual(response.data.models.map(model => model.modelId), ["first", "second"]);
    const published = await worker.waitFor(() => worker.events.slice(start).find(event => event.type === "catalog" && !event.data.refreshing));
    assert.deepEqual(published.data.models.map(model => model.modelId), ["first", "second"]);
    const canonical = await worker.command("get_catalog");
    assert.deepEqual(canonical.data.models.map(model => model.modelId), ["first", "second"]);
  } finally { await worker.close(); }
});

test("project queries use their captured settings on one retained model runtime", async () => {
  const worker = await fixture();
  try {
    const { first, second } = projectSettings(worker);
    for (const [context, expected] of [[first, "first"], [second, "second"], [first, "first"]]) {
      const response = await worker.command("query_catalog", { context });
      assert.equal(response.success, true);
      assert.equal(response.data.defaultModel.modelId, expected);
      assert.deepEqual(response.data.models.map(model => model.modelId), [expected]);
    }
    assert.equal(worker.state.creations, 1);
    assert.equal(worker.state.calls.length, 1);
  } finally { await worker.close(); }
});

test("refresh publication keeps its originating project during another project query", async () => {
  const worker = await fixture();
  const entered = deferred();
  const release = deferred();
  try {
    const { first, second } = projectSettings(worker);
    await worker.command("get_catalog", { context: first });
    worker.state.refresh = async () => { entered.resolve(); await release.promise; };
    const start = worker.events.length;
    await worker.command("refresh_catalog", { context: first });
    await entered.promise;
    const other = await worker.command("query_catalog", { context: second });
    assert.deepEqual(other.data.models.map(model => model.modelId), ["second"]);
    release.resolve();
    const published = await worker.waitFor(() => worker.events.slice(start).find(event => event.type === "catalog" && !event.data.refreshing));
    assert.equal(published.data.defaultModel.modelId, "first");
    assert.deepEqual(published.data.models.map(model => model.modelId), ["first"]);
    assert.equal(worker.state.creations, 1);
  } finally { release.resolve(); await worker.close(); }
});

test("login persistence keeps its originating settings during another project query", async () => {
  const worker = await fixture();
  const entered = deferred();
  const release = deferred();
  try {
    const { first, second, flushes } = projectSettings(worker);
    await worker.command("get_catalog", { context: first });
    worker.state.login = async () => { entered.resolve(); await release.promise; };
    const login = worker.command("login", { context: first, provider: "native", method: "oauth" });
    await entered.promise;
    const other = await worker.command("query_catalog", { context: second });
    assert.deepEqual(other.data.models.map(model => model.modelId), ["second"]);
    release.resolve();
    const response = await login;
    assert.equal(response.success, true);
    assert.equal(response.data.defaultModel.modelId, "first");
    assert.deepEqual(response.data.models.map(model => model.modelId), ["first"]);
    assert.deepEqual(flushes, [first.cwd]);
    assert.equal(worker.state.creations, 1);
  } finally { release.resolve(); await worker.close(); }
});

test("warm catalogs and queries return before saved settings finish reloading", async () => {
  const worker = await fixture();
  const reload = deferred();
  try {
    await worker.command("get_catalog");
    worker.state.savedModel = "second";
    worker.state.reload = () => reload.promise;
    const response = await worker.command("get_catalog");
    assert.equal(response.data.defaultModel.modelId, "first");
    const query = await worker.command("query_catalog", { query: { modelSearch: "Second" } });
    assert.deepEqual(query.data.models.map(model => model.modelId), ["second"]);
    const reopened = await worker.command("get_catalog");
    assert.equal(reopened.data.models.length, 2);
    reload.resolve();
    const updated = await worker.waitFor(() => worker.events.find(event => event.type === "catalog" && event.data.defaultModel.modelId === "second"));
    assert.equal(updated.data.defaultModel.modelId, "second");
    assert.equal(worker.state.calls.length, 2);
  } finally { reload.resolve(); await worker.close(); }
});

test("a queued network refresh can be cancelled while local revalidation is pending", async () => {
  const worker = await fixture();
  const reload = deferred();
  try {
    await worker.command("get_catalog");
    worker.state.reload = () => reload.promise;
    await worker.command("get_catalog");
    const refreshing = await worker.command("refresh_catalog");
    assert.equal(refreshing.data.refreshing, true);
    const cancelled = worker.command("cancel_refresh");
    const query = await worker.command("query_catalog");
    assert.equal(query.data.models.length, 2);
    assert.equal(worker.state.calls.filter(options => options.allowNetwork !== false).length, 0);
    reload.resolve();
    const response = await cancelled;
    assert.equal(response.data.refreshing, false);
    assert.equal(response.data.refreshError, null);
    assert.equal(worker.state.calls.filter(options => options.allowNetwork !== false).length, 0);
  } finally { reload.resolve(); await worker.close(); }
});

test("selection cancels network refresh and applies the chosen default", async () => {
  const worker = await fixture();
  try {
    await worker.command("get_catalog");
    worker.state.refresh = options => options.allowNetwork === false ? Promise.resolve() : new Promise((resolve, reject) => {
      options.signal.addEventListener("abort", () => reject(new Error("Cancelled")), { once: true });
    });
    await worker.command("refresh_catalog");
    const query = await worker.command("query_catalog");
    assert.equal(query.data.models.length, 2);
    const selected = await worker.command("set_default", { model: { provider: "native", modelId: "second" } });
    assert.equal(selected.success, true);
    assert.equal(selected.data.defaultModel.modelId, "second");
    assert.equal(selected.data.refreshing, false);
    assert.equal(selected.data.refreshError, null);
  } finally { await worker.close(); }
});

test("a new login can follow a cancelled login on the retained worker", async () => {
  const worker = await fixture();
  const entered = deferred();
  let attempts = 0;
  try {
    await worker.command("get_catalog");
    worker.state.login = options => {
      if (++attempts > 1) return Promise.resolve();
      entered.resolve();
      return new Promise((resolve, reject) => {
        options.signal.addEventListener("abort", () => reject(new Error("Authentication cancelled.")), { once: true });
      });
    };
    const first = worker.command("login", { id: "cancelled-login", provider: "native", method: "oauth" });
    await entered.promise;
    const competing = await worker.command("login", { provider: "native", method: "oauth" });
    assert.equal(competing.success, false);
    assert.equal(attempts, 1);
    worker.dispatch("cancel_auth", { requestId: "cancelled-login" });
    const next = worker.command("login", { provider: "native", method: "oauth" });
    assert.equal((await first).success, false);
    assert.equal((await next).success, true);
    assert.equal(attempts, 2);
  } finally { worker.dispatch("cancel_auth", { requestId: "cancelled-login" }); await worker.close(); }
});

test("authentication events and closed prompts identify their login command", async () => {
  const worker = await fixture();
  try {
    worker.state.login = async options => {
      options.notify({ type: "auth_url", url: "https://provider.example/login" });
      const secret = await options.prompt({ type: "secret", message: "Enter key" });
      options.notify({ type: "status", message: `Received ${secret}` });
      await options.prompt({ type: "manual_code", message: "Enter code" });
    };
    const login = worker.command("login", { id: "login-prompts", provider: "native", method: "oauth" });
    const first = await worker.waitFor(() => worker.events.find(event => event.type === "auth_prompt"));
    worker.dispatch("auth_response", { promptId: first.prompt.id, value: "transient-private-key" });
    const second = await worker.waitFor(() => worker.events.find(event => event.type === "auth_prompt" && event.prompt.type === "manual_code"));
    worker.dispatch("cancel_auth", { requestId: "login-prompts" });
    assert.equal((await login).success, false);
    const events = worker.events.filter(event => event.type.startsWith("auth_"));
    assert.deepEqual(events.map(event => event.type), ["auth_event", "auth_prompt", "auth_event", "auth_prompt", "auth_prompt_closed"]);
    assert.deepEqual(events.map(event => event.requestId), events.map(() => "login-prompts"));
    assert.equal(events.at(-1).promptId, second.prompt.id);
    assert.equal(events.find(event => event.event?.type === "status").event.message, "Received [redacted]");
  } finally { worker.dispatch("cancel_auth", { requestId: "login-prompts" }); await worker.close(); }
});

test("a connected provider writes credentials only when its draft is saved", async () => {
  const worker = await fixture();
  try {
    const credential = { type: "oauth", access: "new-access", refresh: "new-refresh", expires: 1 };
    const written = [];
    let authorizations = 0;
    worker.state.configured = false;
    worker.state.provider.auth = { oauth: { name: "Account", login: async () => {
      authorizations++;
      return credential;
    } } };
    worker.state.login = async (interaction, provider, method) => {
      assert.equal(method, "oauth");
      written.push(await worker.state.runtime.getProvider(provider).auth.oauth.login(interaction));
      worker.state.configured = true;
    };
    const cancelled = await worker.command("login", { provider: "native", method: "oauth", draftId: "cancelled" });
    assert.equal(cancelled.success, true);
    assert.equal(cancelled.data.connectedDraftId, "cancelled");
    assert.equal(cancelled.data.providers[0].configured, false);
    assert.deepEqual(written, []);

    const discarded = await worker.command("discard_provider", { draftId: "cancelled" });
    assert.equal(discarded.data.connectedDraftId, null);
    assert.equal((await worker.command("save_provider", { draftId: "cancelled" })).success, false);
    assert.deepEqual(written, []);

    await worker.command("login", { provider: "native", method: "oauth", draftId: "kept" });
    const saved = await worker.command("save_provider", { draftId: "kept" });
    assert.equal(saved.success, true);
    assert.equal(saved.data.connectedDraftId, null);
    assert.equal(saved.data.providers[0].configured, true);
    assert.deepEqual(written, [credential]);
    assert.equal(authorizations, 2);
    assert.equal(JSON.stringify(worker.events).includes(credential.access), false);
    assert.equal(JSON.stringify(worker.events).includes(credential.refresh), false);
  } finally { await worker.close(); }
});

test("authentication notifications stay scoped across a cancelled login handoff", async () => {
  const worker = await fixture();
  const firstEntered = deferred();
  const firstAborted = deferred();
  const releaseFirst = deferred();
  const secondEntered = deferred();
  const releaseSecond = deferred();
  let firstNotify;
  let secondNotify;
  try {
    worker.state.login = async options => {
      if (!firstNotify) {
        firstNotify = options.notify;
        await options.prompt({ type: "secret", message: "Enter key" });
        options.signal.addEventListener("abort", () => firstAborted.resolve(), { once: true });
        firstEntered.resolve();
        await releaseFirst.promise;
        throw new Error("Authentication cancelled.");
      }
      secondNotify = options.notify;
      secondEntered.resolve();
      await releaseSecond.promise;
    };
    const first = worker.command("login", { id: "first-login", provider: "native", method: "oauth" });
    const prompt = await worker.waitFor(() => worker.events.find(event => event.type === "auth_prompt"));
    worker.dispatch("auth_response", { promptId: prompt.prompt.id, value: "cancelled-private-key" });
    await firstEntered.promise;
    worker.dispatch("cancel_auth", { requestId: "first-login" });
    await firstAborted.promise;
    const second = worker.command("login", { id: "second-login", provider: "native", method: "oauth" });
    firstNotify({ type: "status", message: "Cancelled cancelled-private-key" });
    const cancelled = worker.events.at(-1);
    assert.equal(cancelled.requestId, "first-login");
    assert.equal(cancelled.event.message, "Cancelled [redacted]");
    releaseFirst.resolve();
    assert.equal((await first).success, false);
    await secondEntered.promise;
    const eventCount = worker.events.length;
    firstNotify({ type: "status", message: "Delayed first event" });
    assert.equal(worker.events.length, eventCount);
    secondNotify({ type: "status", message: "Second active" });
    const notifications = worker.events.filter(event => event.type === "auth_event");
    assert.deepEqual(notifications.slice(-2).map(event => [event.requestId, event.event.message]), [
      ["first-login", "Cancelled [redacted]"],
      ["second-login", "Second active"],
    ]);
    releaseSecond.resolve();
    assert.equal((await second).success, true);
  } finally {
    releaseFirst.resolve();
    releaseSecond.resolve();
    worker.dispatch("cancel_auth", { requestId: "second-login" });
    await worker.close();
  }
});

test("cancelling a queued login prevents it from starting after the previous attempt finishes", async () => {
  const worker = await fixture();
  const firstEntered = deferred();
  const firstAborted = deferred();
  const releaseFirst = deferred();
  let attempts = 0;
  try {
    worker.state.login = async options => {
      if (++attempts > 1) return;
      options.signal.addEventListener("abort", () => firstAborted.resolve(), { once: true });
      firstEntered.resolve();
      await releaseFirst.promise;
      throw new Error("Authentication cancelled.");
    };
    const first = worker.command("login", { id: "first-login", provider: "native", method: "oauth" });
    await firstEntered.promise;
    worker.dispatch("cancel_auth", { requestId: "first-login" });
    await firstAborted.promise;
    const second = worker.command("login", { id: "second-login", provider: "native", method: "oauth" });
    worker.dispatch("cancel_auth", { requestId: "second-login" });
    releaseFirst.resolve();
    assert.equal((await first).success, false);
    assert.equal((await second).success, false);
    assert.equal(attempts, 1);
    const third = await worker.command("login", { id: "third-login", provider: "native", method: "oauth" });
    assert.equal(third.success, true);
    assert.equal(attempts, 2);
  } finally {
    releaseFirst.resolve();
    worker.dispatch("cancel_auth", { requestId: "first-login" });
    worker.dispatch("cancel_auth", { requestId: "second-login" });
    await worker.close();
  }
});

test("text-only models stay excluded after catalog refresh and cannot become defaults", async () => {
  const worker = await fixture();
  try {
    worker.state.models.push({ provider: "native", id: "text-only", name: "Text only", input: ["text"] });
    const initial = await worker.command("get_catalog");
    assert.deepEqual(initial.data.models.map(model => model.modelId), ["first", "second"]);
    assert.deepEqual(initial.data.displayModels.map(model => model.modelId), ["first", "second"]);
    const query = await worker.command("query_catalog", { query: { modelSearch: "Text", scope: "all" } });
    assert.deepEqual(query.data.models, []);
    const rejected = await worker.command("set_default", { model: { provider: "native", modelId: "text-only" } });
    assert.equal(rejected.success, false);
    assert.match(rejected.error, /supporting images/);
    assert.equal(worker.state.savedModel, "first");
    await worker.command("query_catalog", { query: { modelSearch: "", scope: "all" } });
    worker.state.refresh = async () => {
      worker.state.models.push({ provider: "native", id: "new-text", name: "New text", input: ["text"] });
      worker.state.models.push({ provider: "native", id: "new-image", name: "New image", input: ["text", "image"] });
    };
    await worker.command("refresh_catalog");
    const refreshed = await worker.waitFor(() => worker.events.find(event => event.type === "catalog" && !event.data.refreshing && event.data.models.some(model => model.modelId === "new-image")));
    assert.deepEqual(refreshed.data.models.map(model => model.modelId), ["first", "second", "new-image"]);
  } finally { await worker.close(); }
});

test("runtime lookup and availability expose image models and reject text-only selection", async () => {
  const worker = await fixture();
  try {
    worker.state.models.push({ provider: "native", id: "text-only", name: "Text only", input: ["text"] });
    const runtime = worker.state.runtime;
    assert.deepEqual(runtime.getModels().map(model => model.id), ["first", "second"]);
    assert.deepEqual((await runtime.getAvailable()).map(model => model.id), ["first", "second"]);
    assert.deepEqual(runtime.getAvailableSnapshot().map(model => model.id), ["first", "second"]);
    assert.equal(runtime.getModel("native", "first").id, "first");
    assert.equal(runtime.getModelName("native", "text-only"), "Text only");
    assert.throws(() => runtime.getModel("native", "text-only"), /supporting images/);
    assert.equal(runtime.getModel("native", "missing"), undefined);
  } finally { await worker.close(); }
  assert.equal(worker.state.runtime.dispose.mock.callCount(), 1);
});

test("logout_provider removes stored credentials and updates catalog", async () => {
  const worker = await fixture();
  try {
    const removed = [];
    worker.state.runtime.getProviderAuthStatus = () => ({ configured: worker.state.configured ?? true, source: (worker.state.configured ?? true) ? "stored" : undefined });
    worker.state.logout = async provider => {
      removed.push(provider);
      worker.state.configured = false;
    };
    const before = await worker.command("get_catalog");
    assert.equal(before.data.providers[0].removable, true);
    assert.equal(before.data.providers[0].status, "API key saved");
    const after = await worker.command("logout_provider", { provider: "native" });
    assert.equal(after.success, true);
    assert.deepEqual(removed, ["native"]);
    assert.equal(after.data.providers[0].configured, false);
    assert.equal(after.data.providers[0].removable, false);
    assert.equal(after.data.providers[0].status, null);
    worker.state.runtime.getProviderAuthStatus = () => ({ configured: true, source: "env", label: "DEEPSEEK_API_KEY" });
    const envCatalog = await worker.command("get_catalog");
    assert.equal(envCatalog.data.providers[0].status, "Environment key");
  } finally { await worker.close(); }
});
