import { AuthenticationAttempt } from "./redact.mjs";
import { createModelRuntime, defaultModel, defaultModelEffort, initializeDefaultModel, setDefaultModel, setModelEffort } from "./models.mjs";

function formatAuthStatus(status, activeMethod) {
  if (!status?.configured) return null;
  if (status.source === "env" || (typeof status.label === "string" && /^[A-Z][A-Z0-9_]+$/.test(status.label))) {
    return "Environment key";
  }
  if (typeof status.label === "string" && status.label.trim() && status.label !== "stored") {
    return status.label;
  }
  if (status.source === "stored") {
    return activeMethod === "oauth" ? "Signed in" : "API key saved";
  }
  return "Configured";
}

export async function catalog(runtime, settings, resolveModelScopeWithDiagnostics, thinking, query = {}, context = {}) {
  const { scopedModels, diagnostics } = await resolveModelScopeWithDiagnostics(settings.getEnabledModels() ?? [], runtime);
  const available = runtime.getAvailableSnapshot();
  const scope = query.scope ?? (scopedModels.length ? "scoped" : "all");
  const defaultRef = defaultModel(settings);
  const matches = (search, values) => values.some(value => String(value ?? "").toLowerCase().includes((search ?? "").trim().toLowerCase()));
  const source = scope === "scoped" ? scopedModels.map(item => item.model) : available;
  const models = source.filter(model => matches(query.modelSearch, [model.provider, model.id, model.name]));
  if (scope !== "scoped") {
    const rank = model => context.model?.provider === model.provider && context.model?.modelId === model.id ? 0 : defaultRef?.provider === model.provider && defaultRef?.modelId === model.id ? 1 : 2;
    models.sort((first, second) => rank(first) - rank(second));
  }
  const providers = runtime.getProviders().map(provider => {
    const status = runtime.getProviderAuthStatus(provider.id);
    const activeMethod = status.configured ? runtime.isUsingOAuth(provider.id) ? "oauth" : "api_key" : undefined;
    const statusText = formatAuthStatus(status, activeMethod);
    const methods = [["apiKey", "api_key"], ["oauth", "oauth"]].flatMap(([key, id]) => {
      const method = provider.auth?.[key];
      return method ? [{ id, name: id === "oauth" ? method.loginLabel ?? method.name : method.name, status: activeMethod === id ? statusText ?? "Configured" : "Not configured", interactive: !!method.login, configured: activeMethod === id }] : [];
    });
    return { id: provider.id, name: provider.name ?? provider.id, configured: status.configured, removable: status.source === "stored", status: statusText, methods };
  }).sort((first, second) => first.name.localeCompare(second.name));
  return {
    providers,
    providerMatches: providers.filter(provider => matches(query.providerSearch, [provider.id, provider.name]) && provider.methods.some(method => !query.method || method.id === query.method)).map(provider => provider.id),
    models: models.map(model => ({ provider: model.provider, modelId: model.id, name: model.name })),
    displayModels: available.map(model => ({ provider: model.provider, modelId: model.id, name: model.name })),
    defaultModel: defaultRef, modelEffort: defaultModelEffort(settings, runtime, thinking), scope, hasScopes: scopedModels.length > 0, diagnostics: diagnostics.map(item => item.message),
  };
}

function interactiveAuth(runtime, providerId, method) {
  const provider = runtime.getProvider(providerId);
  const key = method === "oauth" ? "oauth" : method === "api_key" ? "apiKey" : undefined;
  const auth = key && provider?.auth?.[key];
  if (!auth?.login) throw new Error("This provider setup is no longer available.");
  return { provider, key, auth };
}

async function saveCredential(runtime, { providerId, method, credential }) {
  const { provider, key, auth } = interactiveAuth(runtime, providerId, method);
  runtime.registerNativeProvider({ ...provider, auth: { ...provider.auth, [key]: { ...auth, login: async () => credential } } });
  try {
    await runtime.login(providerId, method, {
      notify() {},
      async prompt() { throw new Error("Saving a connected provider cannot request sign-in input."); },
    });
  } finally {
    runtime.unregisterProvider(providerId);
  }
}

export async function createSettingsSession(send, { cwd, ModelRuntime, readStoredCredential, SettingsManager, resolveModelScopeWithDiagnostics, thinking }) {
  const runtime = await createModelRuntime({ ModelRuntime, readStoredCredential });
  let settings;
  try {
    settings = SettingsManager.create(cwd, "/credentials");
    await initializeDefaultModel(settings, runtime, thinking);
  } catch (error) {
    try { await runtime.dispose(); } catch {}
    throw error;
  }
  let context = {};
  let refreshing;
  let revalidating;
  let operations = Promise.resolve();
  let snapshotServed = false;
  let refreshState = {};
  let revision = 0;
  let login;
  let draft;
  let closed = false;
  let closePromise;
  const logins = new Map();
  let sequence = 0;
  const emit = event => { if (!closed) send(event, login?.redact ?? runtime.serializeEvent); };
  const response = (command, data, error) => {
    if (command.id !== undefined) emit({ type: "response", id: command.id, success: !error, data, error });
  };
  const snapshot = async (selectedSettings = settings, selectedContext = context, query = {}) => ({
    ...await catalog(runtime, selectedSettings, resolveModelScopeWithDiagnostics, thinking, query, selectedContext),
    ...refreshState, connectedDraftId: draft?.id ?? null,
  });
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
    if (refreshing) return Promise.resolve();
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
    return publish(selectedSettings, selectedContext);
  }
  async function handleCommand(command) {
    if (closed) return;
    let attempt;
    try {
      if (command.type === "login") {
        attempt = new AuthenticationAttempt(runtime.serializeEvent);
        logins.set(command.id, attempt);
      }
      const selectedContext = command.context ?? context;
      const selectedSettings = command.context ? SettingsManager.create(selectedContext.cwd, "/credentials") : settings;
      if (command.type === "auth_response") {
        login?.respond(command.promptId, command.value);
      } else if (command.type === "cancel_auth") {
        logins.get(command.requestId)?.controller.abort();
        if (draft && draft.requestId === command.requestId) {
          draft = undefined;
          await publish();
        }
      } else if (command.type === "login") {
        while (login?.controller.signal.aborted) await login.finished;
        attempt.controller.signal.throwIfAborted();
        if (login) throw new Error("Authentication is already running.");
        login = attempt;
        const emitAuth = event => {
          if (!closed && login === attempt) send({ ...event, requestId: command.id }, attempt.redact);
        };
        await stopRefresh();
        attempt.controller.signal.throwIfAborted();
        context = selectedContext;
        settings = selectedSettings;
        await operate(async () => {
          const { provider: providerId, method, draftId } = command;
          const signal = attempt.controller.signal;
          const interaction = {
            signal,
            notify: event => emitAuth({ type: "auth_event", event }),
            prompt: request => attempt.request(request, String(++sequence), emitAuth),
          };
          const options = { agentName: process.env.APP_NAME, getDeviceId: () => selectedSettings.getOrCreateDeviceId() };
          let credential;
          try {
            signal.throwIfAborted();
            if (draftId) {
              const { auth } = interactiveAuth(runtime, providerId, method);
              credential = await auth.login(interaction, options);
            } else {
              await runtime.login(providerId, method, interaction, options);
            }
          } finally {
            await selectedSettings.flush();
            if (selectedSettings.drainErrors().length) throw new Error("Could not save authentication settings.");
          }
          await selectedSettings.reload();
          if (draftId) {
            signal.throwIfAborted();
            draft = { id: draftId, requestId: command.id, providerId, method, credential };
            await publish(selectedSettings, selectedContext);
          }
        });
        if (!command.draftId) await refresh(command.provider, selectedSettings, selectedContext);
        response(command, await snapshot(selectedSettings, selectedContext));
      } else if (command.type === "save_provider") {
        await stopRefresh();
        const providerId = await operate(async () => {
          if (!draft || draft.id !== command.draftId) throw new Error("Connect the provider before saving.");
          const selectedDraft = draft;
          await saveCredential(runtime, selectedDraft);
          draft = undefined;
          return selectedDraft.providerId;
        });
        context = selectedContext;
        settings = selectedSettings;
        await refresh(providerId, selectedSettings, selectedContext);
        response(command, await snapshot(selectedSettings, selectedContext));
      } else if (command.type === "discard_provider") {
        await operate(async () => {
          if (!draft || draft.id !== command.draftId) return;
          draft = undefined;
          await publish(selectedSettings, selectedContext);
        });
        response(command, await snapshot(selectedSettings, selectedContext));
      } else if (command.type === "logout_provider") {
        await operate(async () => {
          await runtime.logout(command.provider);
          if (draft && draft.providerId === command.provider) draft = undefined;
          await publish(selectedSettings, selectedContext);
        });
        response(command, await snapshot(selectedSettings, selectedContext));
      } else if (command.type === "get_catalog") {
        context = selectedContext;
        settings = selectedSettings;
        const data = await snapshot(selectedSettings, selectedContext);
        const firstSnapshot = !snapshotServed;
        snapshotServed = true;
        const saved = data.defaultModel;
        if (firstSnapshot && saved && data.providers.some(provider => provider.id === saved.provider && provider.configured) &&
            !data.displayModels.some(model => model.provider === saved.provider && model.modelId === saved.modelId)) {
          refresh(saved.provider, selectedSettings, selectedContext);
          response(command, { ...data, ...refreshState });
        } else {
          response(command, data);
          if (!firstSnapshot && !refreshing) revalidate(selectedSettings, selectedContext);
        }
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
        await operate(() => setDefaultModel(selectedSettings, runtime, command.model, thinking));
        await publish(selectedSettings, selectedContext);
        response(command, await snapshot(selectedSettings, selectedContext));
      } else if (command.type === "set_model_effort") {
        await stopRefresh();
        context = selectedContext;
        settings = selectedSettings;
        await operate(() => setModelEffort(selectedSettings, runtime, command.model, command.level, thinking));
        await publish(selectedSettings, selectedContext);
        response(command, await snapshot(selectedSettings, selectedContext));
      }
    } catch (error) {
      response(command, undefined, command.type === "login" ? `Could not authenticate ${runtime.getProvider(command.provider)?.name ?? command.provider}: ${error.message}` : error.message);
    } finally {
      if (attempt) {
        attempt.finish();
        logins.delete(command.id);
        if (login === attempt) login = undefined;
      }
    }
  }

  function close() {
    closed = true;
    for (const attempt of logins.values()) attempt.controller.abort();
    return (closePromise ??= (async () => {
      let primaryError;
      try { await stopRefresh(); } catch (error) { primaryError ??= error; }
      try { await login?.finished; } catch (error) { primaryError ??= error; }
      try { await operations; } catch (error) { primaryError ??= error; }
      try { await runtime.dispose(); } catch (error) { primaryError ??= error; }
      if (primaryError !== undefined) throw primaryError;
    })());
  }

  emit({ type: "ready" });
  return { command: handleCommand, close };
}
