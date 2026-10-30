import { readFileSync } from "node:fs";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { stripVTControlCharacters } from "node:util";

const piImport = path => import(pathToFileURL(join(process.env.PI_DURABLE_SOURCE, "packages/coding-agent/src", path)));

function rememberAuthResponse(secrets, value) {
  if (!value) return;
  secrets.add(value);
  secrets.add(encodeURIComponent(value));
  try {
    const url = new URL(value);
    for (const [key, item] of [...url.searchParams, ...new URLSearchParams(url.hash.slice(1))]) if (/code|token|state|secret|key/i.test(key) && item) {
      secrets.add(item);
      secrets.add(encodeURIComponent(item));
    }
  } catch {}
}

export class AuthenticationAttempt {
  controller = new AbortController();
  #prompt;
  #secrets = new Set();
  #complete;
  finished = new Promise(resolve => { this.#complete = resolve; });

  request(request, id, send) {
    request.signal?.throwIfAborted();
    this.controller.signal.throwIfAborted();
    let abort;
    const result = new Promise((resolve, reject) => {
      this.#prompt = { id, type: request.type, resolve };
      abort = () => {
        if (this.#prompt?.id === id) {
          this.#prompt = undefined;
          send({ type: "auth_prompt_closed", promptId: id });
        }
        reject(new Error("Authentication cancelled."));
      };
      request.signal?.addEventListener("abort", abort, { once: true });
      this.controller.signal.addEventListener("abort", abort, { once: true });
      const { signal, ...fields } = request;
      send({ type: "auth_prompt", prompt: { ...fields, id } });
    });
    return result.finally(() => {
      request.signal?.removeEventListener("abort", abort);
      this.controller.signal.removeEventListener("abort", abort);
      if (this.#prompt?.id === id) this.#prompt = undefined;
    });
  }

  respond(id, value) {
    if (this.#prompt?.id !== id) return;
    const prompt = this.#prompt;
    if (prompt.type === "secret" || prompt.type === "manual_code") rememberAuthResponse(this.#secrets, value);
    this.#prompt = undefined;
    prompt.resolve(value);
  }

  redact = (event, directory) => redact(event, directory, this.#secrets);

  finish() {
    this.controller.abort();
    this.#prompt = undefined;
    this.#secrets.clear();
    this.#complete();
  }
}

export function defaultModel(settings) {
  const provider = settings.getDefaultProvider();
  const modelId = settings.getDefaultModel();
  return provider && modelId ? { provider, modelId } : null;
}

export async function flushSettings(settings) {
  await settings.flush();
  if (settings.drainErrors().length) throw new Error("Could not save model settings.");
}

export async function setDefaultModel(settings, runtime, model) {
  const { persistDefaultModel } = await piImport("core/model-selection.ts");
  await settings.reload();
  await persistDefaultModel(settings, runtime, model);
  await flushSettings(settings);
}

export function redact(event, directory = "/credentials", transientSecrets = []) {
  const secrets = [process.env.DEEPSEEK_API_KEY, ...transientSecrets];
  const collect = value => {
    if (typeof value === "string" && value.length > 0) secrets.push(value);
    else if (value && typeof value === "object") Object.values(value).forEach(collect);
  };
  try { Object.values(JSON.parse(readFileSync(join(directory, "auth.json"), "utf8"))).forEach(credential => {
    for (const [key, value] of Object.entries(credential)) {
      if (/^(key|access|refresh)$|token|secret|password|authorization/i.test(key)) collect(value);
      if (key === "env") for (const [name, item] of Object.entries(value ?? {})) {
        if (/key|token|secret|password|authorization|credential/i.test(name)) collect(item);
      }
    }
  }); } catch {}
  const textFields = new Set(["text", "content", "error", "message", "delta", "errorMessage", "instructions", "refreshError", "selectionError", "activityMessage"]);
  const pattern = new RegExp(secrets.filter(Boolean).sort((a, b) => b.length - a.length).map(secret => secret.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")).join("|") || "(?!)", "g");
  return JSON.stringify(event, (key, value) => textFields.has(key) && typeof value === "string" ? value.replace(pattern, "[redacted]") : value);
}

export async function createModelRuntime() {
  const { ModelRuntime } = await import("@earendil-works/pi-coding-agent");
  const { FileModelsStore } = await piImport("core/models-store.ts");
  const runtime = await ModelRuntime.create({ authPath: "/credentials/auth.json", modelsPath: null, modelsStore: new FileModelsStore("/credentials/models-store.json") });
  const supportsImages = model => model.input.includes("image");
  const getModels = runtime.getModels.bind(runtime);
  const getModel = runtime.getModel.bind(runtime);
  const getAvailable = runtime.getAvailable.bind(runtime);
  const getAvailableSnapshot = runtime.getAvailableSnapshot.bind(runtime);
  runtime.getModels = (...args) => getModels(...args).filter(supportsImages);
  runtime.getModel = (...args) => {
    const model = getModel(...args);
    if (model && !supportsImages(model)) throw new Error("Only models supporting images can be selected.");
    return model;
  };
  runtime.getAvailable = async (...args) => (await getAvailable(...args)).filter(supportsImages);
  runtime.getAvailableSnapshot = () => getAvailableSnapshot().filter(supportsImages);
  return runtime;
}

export async function initializeDefaultModel() {
  if (!process.env.DEEPSEEK_API_KEY) return;
  const { SettingsManager } = await import("@earendil-works/pi-coding-agent");
  const settings = SettingsManager.create("/workspace", "/credentials", { projectTrusted: false });
  const saved = settings.getGlobalSettings();
  if (saved.defaultProvider !== undefined || saved.defaultModel !== undefined) return;
  const runtime = await createModelRuntime();
  const { findInitialAgentModel } = await piImport("experimental/durable/harness-setup.ts");
  const { model } = await findInitialAgentModel(settings, runtime);
  if (model) await setDefaultModel(settings, runtime, model);
}

export async function catalog(runtime, settings, query = {}, context = {}) {
  const [{ selectModelRows }, { selectProviderRows, formatAuthSelectorProviderStatus, formatAuthSelectorProviderType }, { getLoginProviderOptions }, { resolveModelScopeWithDiagnostics, initTheme }] = await Promise.all([
    piImport("modes/interactive/components/model-selector.ts"), piImport("modes/interactive/components/oauth-selector.ts"), piImport("modes/interactive/provider-selection.ts"), import("@earendil-works/pi-coding-agent"),
  ]);
  initTheme(undefined, false);
  const { scopedModels, diagnostics } = await resolveModelScopeWithDiagnostics(settings.getEnabledModels() ?? [], runtime);
  const available = runtime.getAvailableSnapshot();
  const scope = query.scope ?? (scopedModels.length ? "scoped" : "all");
  const current = context.model && { ...context.model, id: context.model.modelId };
  const defaultRef = defaultModel(settings);
  const models = selectModelRows(scope === "scoped" ? scopedModels.map(item => item.model) : available, current, defaultRef && { provider: defaultRef.provider, id: defaultRef.modelId }, query.modelSearch ?? "", scope === "scoped").map(({ model }) => ({ provider: model.provider, modelId: model.id, name: model.name }));
  const options = getLoginProviderOptions(runtime);
  const statusText = option => stripVTControlCharacters(formatAuthSelectorProviderStatus(option)).replace(/^[^a-zA-Z0-9]+/, "");
  const providerOptions = selectProviderRows(query.method ? options.filter(option => option.authType === query.method) : options, query.providerSearch ?? "");
  return {
    providers: runtime.getProviders().map(provider => {
      const authStatus = runtime.getProviderAuthStatus(provider.id);
      return {
        id: provider.id, name: provider.name ?? provider.id,
        configured: authStatus.configured,
        status: options.filter(option => option.id === provider.id && option.status?.type === option.authType).map(option => `${stripVTControlCharacters(formatAuthSelectorProviderType(option.status.type, option.subscription))}: ${statusText(option)}`)[0] ?? authStatus.label ?? authStatus.source ?? null,
        methods: options.filter(option => option.id === provider.id).map(option => ({ id: option.authType, name: option.authType === "oauth" ? option.method.loginLabel ?? option.method.name : option.method.name, status: statusText(option), interactive: !!option.method.login })),
      };
    }).sort((a, b) => a.name.localeCompare(b.name)),
    providerMatches: providerOptions.map(option => option.id),
    models, displayModels: available.map(model => ({ provider: model.provider, modelId: model.id, name: model.name })), defaultModel: defaultRef, scope, hasScopes: scopedModels.length > 0, diagnostics: diagnostics.map(item => item.message),
  };
}

export async function settingsWorker(input, send) {
  const runtime = await createModelRuntime();
  const { SettingsManager } = await import("@earendil-works/pi-coding-agent");
  let settings;
  let context = {};
  let refreshing;
  let revalidating;
  let operations = Promise.resolve();
  let snapshotServed = false;
  let refreshState = {};
  let revision = 0;
  let login;
  const logins = new Map();
  let sequence = 0;
  const emit = event => send(event, login?.redact);
  const response = (command, data, error) => {
    if (command.id !== undefined) emit({ type: "response", id: command.id, success: !error, data, error });
  };
  const snapshot = async (selectedSettings = settings, selectedContext = context, query = {}) => ({ ...await catalog(runtime, selectedSettings, query, selectedContext), ...refreshState });
  const publish = async (selectedSettings = settings, selectedContext = context) => emit({ type: "catalog", revision: ++revision, data: await snapshot(selectedSettings, selectedContext) });
  function operate(action) {
    const work = operations.then(action);
    operations = work.catch(() => {});
    return work;
  }
  function revalidate(selectedSettings, selectedContext) {
    if (revalidating) return;
    revalidating = operate(async () => {
      try {
        await selectedSettings.reload();
        await runtime.refresh({ allowNetwork: false });
      } catch (error) {
        refreshState = { ...refreshState, refreshError: `Could not reload provider settings: ${error.message}` };
      }
      await publish(selectedSettings, selectedContext);
    }).finally(() => { revalidating = undefined; });
  }
  async function stopRefresh() {
    refreshing?.controller.abort();
    await refreshing?.work;
  }
  function refresh(provider, selectedSettings = settings, selectedContext = context) {
    if (refreshing) return;
    const controller = new AbortController();
    const state = { controller };
    refreshing = state;
    refreshState = { refreshing: true, refreshError: null };
    let timedOut = false;
    const timer = setTimeout(() => { timedOut = true; controller.abort(); }, 15_000);
    state.work = operate(async () => {
      try {
        controller.signal.throwIfAborted();
        const result = await runtime.refresh({ signal: controller.signal, ...(provider ? { providers: [provider] } : {}) });
        refreshState = { refreshing: false, refreshError: timedOut ? "Model refresh timed out; showing cached models." : result.errors.size ? `Could not refresh ${[...result.errors.keys()].join(", ")}; showing cached models.` : runtime.getError() ?? null };
      } catch (error) {
        refreshState = { refreshing: false, refreshError: timedOut ? "Model refresh timed out; showing cached models." : controller.signal.aborted ? null : `Could not refresh model catalogs: ${error.message}` };
      } finally {
        clearTimeout(timer);
        refreshing = undefined;
        await publish(selectedSettings, selectedContext);
      }
    });
    void publish(selectedSettings, selectedContext);
  }
  input.on("line", async line => {
    const command = JSON.parse(line);
    let attempt;
    try {
      const selectedContext = command.context ?? context;
      const selectedSettings = command.context ? SettingsManager.create(selectedContext.cwd, "/credentials") : settings;
      if (command.type === "initialize") {
        settings = SettingsManager.create(command.cwd, "/credentials");
      } else if (command.type === "auth_response") {
        login?.respond(command.promptId, command.value);
      } else if (command.type === "cancel_auth") {
        logins.get(command.requestId)?.controller.abort();
      } else if (command.type === "login") {
        attempt = new AuthenticationAttempt();
        logins.set(command.id, attempt);
        while (login?.controller.signal.aborted) await login.finished;
        attempt.controller.signal.throwIfAborted();
        if (login) throw new Error("Authentication is already running.");
        login = attempt;
        const emitAuth = event => {
          if (login === attempt) send({ ...event, requestId: command.id }, attempt.redact);
        };
        await stopRefresh();
        attempt.controller.signal.throwIfAborted();
        context = selectedContext;
        settings = selectedSettings;
        await operate(async () => {
          try {
            attempt.controller.signal.throwIfAborted();
            await runtime.login(command.provider, command.method, {
              signal: attempt.controller.signal,
              notify: event => emitAuth({ type: "auth_event", event }),
              prompt: request => attempt.request(request, String(++sequence), emitAuth),
            }, { agentName: process.env.APP_NAME, getDeviceId: () => selectedSettings.getOrCreateDeviceId() });
          } finally {
            await selectedSettings.flush();
            if (selectedSettings.drainErrors().length) throw new Error("Could not save authentication settings.");
          }
          await selectedSettings.reload();
        });
        refresh(command.provider, selectedSettings, selectedContext);
        response(command, await snapshot(selectedSettings, selectedContext));
      } else if (command.type === "get_catalog") {
        context = selectedContext;
        settings = selectedSettings;
        response(command, await snapshot(selectedSettings, selectedContext));
        if (snapshotServed) revalidate(selectedSettings, selectedContext);
        snapshotServed = true;
      } else if (command.type === "query_catalog") {
        response(command, await snapshot(selectedSettings, selectedContext, command.query ?? {}));
      } else if (command.type === "refresh_catalog") {
        context = selectedContext;
        settings = selectedSettings;
        refresh(undefined, selectedSettings, selectedContext);
        response(command, await snapshot(selectedSettings, selectedContext));
      } else if (command.type === "cancel_refresh") {
        await stopRefresh();
        response(command, await snapshot());
      } else if (command.type === "set_default") {
        await stopRefresh();
        context = selectedContext;
        settings = selectedSettings;
        await operate(() => setDefaultModel(selectedSettings, runtime, command.model));
        await publish(selectedSettings, selectedContext);
        response(command, await snapshot(selectedSettings, selectedContext));
      } else if (command.type === "close") process.exit(0);
    } catch (error) {
      response(command, undefined, command.type === "login" ? `Could not authenticate ${runtime.getProvider(command.provider)?.name ?? command.provider}: ${error.message}` : error.message);
    } finally {
      if (attempt) {
        attempt.finish();
        logins.delete(command.id);
        if (login === attempt) login = undefined;
      }
    }
  });
  send({ type: "ready" });
  input.resume();
}
