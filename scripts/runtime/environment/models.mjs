import { readFileSync, writeFileSync, renameSync, unlinkSync } from "node:fs";
import { randomUUID } from "node:crypto";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

export function savedModel(directory = "/credentials") {
  try { return JSON.parse(readFileSync(join(directory, "default-model.json"), "utf8")); }
  catch (error) { if (error.code === "ENOENT") return null; throw error; }
}

export function redact(event, directory = "/credentials") {
  const secrets = [process.env.DEEPSEEK_API_KEY];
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
  const textFields = new Set(["text", "content", "error", "message", "delta", "errorMessage", "instructions"]);
  const pattern = new RegExp(secrets.filter(Boolean).sort((a, b) => b.length - a.length).map(secret => secret.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")).join("|") || "(?!)", "g");
  return JSON.stringify(event, (key, value) => textFields.has(key) && typeof value === "string" ? value.replace(pattern, "[redacted]") : value);
}

export async function createModelRuntime() {
  const { ModelRuntime } = await import(pathToFileURL(join(process.env.PI_DURABLE_SOURCE, "packages/coding-agent/src/core/model-runtime.ts")));
  const runtime = await ModelRuntime.create({ authPath: "/credentials/auth.json", modelsPath: null, modelsStorePath: "/credentials/models-store.json" });
  if (!savedModel() && runtime.getAvailableSnapshot().some(model => model.provider === "deepseek" && model.id === "deepseek-flash")) await saveDefault(runtime, { provider: "deepseek", modelId: "deepseek-flash" }, true);
  return runtime;
}

export function catalog(runtime) {
  const models = runtime.getAvailableSnapshot().map(model => ({ provider: model.provider, modelId: model.id, name: model.name }));
  return {
    providers: runtime.getProviders().map(provider => ({
      id: provider.id, name: provider.name ?? provider.id,
      authenticated: runtime.hasConfiguredAuth(provider.id),
      methods: [provider.auth.apiKey?.login && { id: "api_key", name: provider.auth.apiKey.name }, provider.auth.oauth && { id: "oauth", name: provider.auth.oauth.loginLabel ?? provider.auth.oauth.name }].filter(Boolean),
    })),
    models, defaultModel: savedModel(),
  };
}

export function requireModel(runtime, model) {
  if (!model || !runtime.getAvailableSnapshot().some(value => value.provider === model.provider && value.id === model.modelId)) throw new Error("Choose a model from an authenticated provider.");
}

export async function saveDefault(runtime, model, initialize = false) {
  requireModel(runtime, model);
  const { FileAuthStorageBackend } = await import(pathToFileURL(join(process.env.PI_DURABLE_SOURCE, "packages/coding-agent/src/core/auth-storage.ts")));
  await new FileAuthStorageBackend("/credentials/auth.json").withLockAsync(async () => {
    if (!initialize || !savedModel()) {
      const temporary = `/credentials/default-model-${randomUUID()}.json`;
      writeFileSync(temporary, JSON.stringify(model), { mode: 0o600 });
      try { renameSync(temporary, "/credentials/default-model.json"); }
      finally { try { unlinkSync(temporary); } catch (error) { if (error.code !== "ENOENT") throw error; } }
    }
    return { result: undefined };
  });
}

export async function settingsWorker(input, send) {
  const runtime = await createModelRuntime();
  let login;
  let prompt;
  let sequence = 0;
  const response = (command, data, error) => send({ type: "response", id: command.id, success: !error, data, error });
  input.on("line", async line => {
    const command = JSON.parse(line);
    try {
      if (command.type === "auth_response") {
        if (prompt?.id === command.promptId) { prompt.resolve(command.value); prompt = undefined; }
      } else if (command.type === "cancel_auth") {
        login?.abort();
      } else if (command.type === "login") {
        if (login) throw new Error("Authentication is already running.");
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
          }, { agentName: "MyBot" });
          if (!savedModel() && runtime.getAvailableSnapshot().length) {
            const model = runtime.getAvailableSnapshot()[0];
            await saveDefault(runtime, { provider: model.provider, modelId: model.id }, true);
          }
          response(command, catalog(runtime));
        } finally { login = undefined; prompt = undefined; }
      } else if (command.type === "get_catalog") {
        await runtime.refresh({ allowNetwork: false });
        response(command, catalog(runtime));
      } else if (command.type === "set_default") {
        await runtime.refresh({ allowNetwork: false });
        await saveDefault(runtime, command.model);
        response(command, catalog(runtime));
      } else if (command.type === "close") process.exit(0);
    } catch (error) { response(command, undefined, command.type === "login" ? "Authentication failed. Try again." : error.message); }
  });
  send({ type: "ready" });
  input.resume();
}
