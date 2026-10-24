import { readFileSync } from "node:fs";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { stripVTControlCharacters } from "node:util";

const submittedSecrets = new Set();
const piImport = path => import(pathToFileURL(join(process.env.PI_DURABLE_SOURCE, "packages/coding-agent/src", path)));

export function rememberAuthResponse(value) {
  if (!value) return;
  submittedSecrets.add(value);
  submittedSecrets.add(encodeURIComponent(value));
  try {
    const url = new URL(value);
    for (const [key, item] of [...url.searchParams, ...new URLSearchParams(url.hash.slice(1))]) if (/code|token|state|secret|key/i.test(key) && item) {
      submittedSecrets.add(item);
      submittedSecrets.add(encodeURIComponent(item));
    }
  } catch {}
}

export function defaultModel(settings) {
  const provider = settings.getDefaultProvider();
  const modelId = settings.getDefaultModel();
  return provider && modelId ? { provider, modelId } : null;
}

export async function setDefaultModel(settings, model) {
  await settings.reload();
  settings.setDefaultModelAndProvider(model.provider, model.modelId);
  await settings.flush();
  if (settings.drainErrors().length) throw new Error("Could not save Pi model settings.");
}

export function redact(event, directory = "/credentials") {
  const secrets = [process.env.DEEPSEEK_API_KEY, ...submittedSecrets];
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
  const textFields = new Set(["text", "content", "error", "message", "delta", "errorMessage", "instructions", "refreshError", "selectionError", "status", "name"]);
  const pattern = new RegExp(secrets.filter(Boolean).sort((a, b) => b.length - a.length).map(secret => secret.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")).join("|") || "(?!)", "g");
  return JSON.stringify(event, (key, value) => textFields.has(key) && typeof value === "string" ? value.replace(pattern, "[redacted]") : value);
}

export async function createModelRuntime() {
  const { ModelRuntime } = await piImport("core/model-runtime.ts");
  const { FileModelsStore } = await piImport("core/models-store.ts");
  return ModelRuntime.create({ authPath: "/credentials/auth.json", modelsPath: null, modelsStore: new FileModelsStore("/credentials/models-store.json") });
}

export async function catalog(runtime, settings, query = {}, context = {}) {
  const [{ selectModelRows }, { selectProviderRows, formatAuthSelectorProviderStatus, formatAuthSelectorProviderType }, { getLoginProviderOptions }, { resolveModelScopeFromModels }, { initTheme }] = await Promise.all([
    piImport("modes/interactive/components/model-selector.ts"), piImport("modes/interactive/components/oauth-selector.ts"), piImport("modes/interactive/provider-selection.ts"), piImport("core/model-resolver.ts"), piImport("modes/interactive/theme/theme.ts"),
  ]);
  initTheme(undefined, false);
  const available = runtime.getAvailableSnapshot();
  const { scopedModels, diagnostics } = resolveModelScopeFromModels(settings.getEnabledModels() ?? [], available);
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

export function requireModel(runtime, model) {
  if (!model || !runtime.getAvailableSnapshot().some(value => value.provider === model.provider && value.id === model.modelId)) throw new Error("Choose an available model.");
}

export async function settingsWorker(input, send) {
  const runtime = await createModelRuntime();
  const { SettingsManager } = await piImport("core/settings-manager.ts");
  const { refreshModelCatalogs } = await piImport("modes/interactive/model-catalog-refresh.ts");
  const { deferAuthenticatedModel, selectAuthenticatedModel } = await piImport("modes/interactive/provider-selection.ts");
  let settings;
  let context = {};
  let query = {};
  let refreshing;
  let refreshState = {};
  let revision = 0;
  let login;
  let prompt;
  let sequence = 0;
  const response = (command, data, error) => {
    if (command.id !== undefined) send({ type: "response", id: command.id, success: !error, data, error });
  };
  const snapshot = async () => ({ ...await catalog(runtime, settings, query, context), ...refreshState });
  const publish = async () => send({ type: "catalog", revision: ++revision, data: await snapshot() });
  async function stopRefresh() {
    refreshing?.controller.abort();
    await refreshing?.work;
  }
  function refresh(provider) {
    if (refreshing) return;
    const controller = new AbortController();
    const state = { controller };
    refreshing = state;
    refreshState = { refreshing: true, refreshError: null };
    let timedOut = false;
    const timer = setTimeout(() => { timedOut = true; controller.abort(); }, 15_000);
    state.work = (async () => {
      try {
        const result = provider ? await runtime.refresh({ providers: [provider], signal: controller.signal }) : await refreshModelCatalogs(runtime, controller.signal);
        refreshState = { refreshing: false, refreshError: timedOut ? "Model refresh timed out; showing cached models." : result.errors.size ? `Could not refresh ${[...result.errors.keys()].join(", ")}; showing cached models.` : runtime.getError() ?? null };
      } catch (error) {
        refreshState = { refreshing: false, refreshError: `Could not refresh model catalogs: ${error.message}` };
      } finally {
        clearTimeout(timer);
        refreshing = undefined;
        await publish();
      }
    })();
    void publish();
  }
  input.on("line", async line => {
    const command = JSON.parse(line);
    try {
      if (command.type === "initialize") {
        settings = SettingsManager.create(command.cwd, "/credentials");
      } else if (command.type === "auth_response") {
        if (prompt?.id === command.promptId) {
          rememberAuthResponse(command.value);
          prompt.resolve(command.value); prompt = undefined;
        }
      } else if (command.type === "cancel_auth") {
        login?.abort();
      } else if (command.type === "login") {
        if (login) throw new Error("Authentication is already running.");
        await stopRefresh();
        context = command.context ?? context;
        const previousContext = context;
        login = new AbortController();
        try {
          await runtime.login(command.provider, command.method, {
            signal: login.signal,
            notify: event => send({ type: "auth_event", event }),
            prompt: request => new Promise((resolve, reject) => {
              const id = String(++sequence);
              prompt = { id, resolve };
              const abort = () => { if (prompt?.id === id) { prompt = undefined; send({ type: "auth_prompt_closed", promptId: id }); } reject(new Error("Authentication cancelled.")); };
              request.signal?.addEventListener("abort", abort, { once: true });
              login.signal.addEventListener("abort", abort, { once: true });
              const { signal, ...fields } = request;
              send({ type: "auth_prompt", prompt: { ...fields, id } });
            }),
          }, { agentName: "MyBot", getDeviceId: () => settings.getOrCreateDeviceId() });
        } finally {
          await settings.flush();
          login = undefined;
          prompt = undefined;
          if (settings.drainErrors().length) throw new Error("Could not save Pi authentication settings.");
        }
        await settings.reload();
        const previousModel = previousContext.model ? runtime.getModel(previousContext.model.provider, previousContext.model.modelId) : undefined;
        const name = runtime.getProvider(command.provider)?.name ?? command.provider;
        const actionLabel = command.method === "oauth" ? `Logged in to ${name}` : `Saved API key for ${name}`;
        const complete = async () => selectAuthenticatedModel(runtime, previousModel, command.provider, actionLabel, async model => {
          send({ type: "authenticated_model", context: previousContext, model: { provider: model.provider, modelId: model.id } });
        });
        const deferred = deferAuthenticatedModel(runtime, previousModel, command.provider);
        let result = deferred ? undefined : await complete();
        refresh(command.provider);
        if (deferred) {
          void refreshing?.work.then(async () => {
            if (context.sessionId === previousContext.sessionId && JSON.stringify(context.model) === JSON.stringify(previousContext.model)) {
              const completed = await complete();
              refreshState = { ...refreshState, selectionError: completed.selectionError };
              await publish();
            }
          });
        }
        response(command, { ...await snapshot(), selectionError: result?.selectionError });
      } else if (command.type === "get_catalog") {
        await runtime.refresh({ allowNetwork: false });
        await settings.reload();
        context = command.context ?? context;
        query = command.query ?? {};
        response(command, await snapshot());
      } else if (command.type === "query_catalog") {
        context = command.context ?? context;
        query = command.query ?? query;
        response(command, await snapshot());
      } else if (command.type === "refresh_catalog") {
        refresh();
        response(command, await snapshot());
      } else if (command.type === "cancel_refresh") {
        await stopRefresh();
        response(command, await snapshot());
      } else if (command.type === "set_default") {
        await runtime.refresh({ allowNetwork: false });
        requireModel(runtime, command.model);
        await setDefaultModel(settings, command.model);
        response(command, await snapshot());
      } else if (command.type === "close") process.exit(0);
    } catch (error) { response(command, undefined, command.type === "login" ? `Could not authenticate ${runtime.getProvider(command.provider)?.name ?? command.provider}: ${error.message}` : error.message); }
  });
  send({ type: "ready" });
  input.resume();
}
