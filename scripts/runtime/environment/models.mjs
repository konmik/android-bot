import { createEventRedactor } from "./redact.mjs";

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
  await settings.reload();
  if (!runtime.getModel(model.provider, model.modelId)) throw new Error("The selected model is unavailable.");
  settings.setDefaultModelAndProvider(model.provider, model.modelId);
  await flushSettings(settings);
}

export async function createModelRuntime({ ModelRuntime, readStoredCredential }) {
  const authPath = "/credentials/auth.json";
  const runtime = await ModelRuntime.create({ authPath, modelsPath: null, modelsStorePath: "/credentials/models-store.json" });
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
  const redactor = await createEventRedactor(runtime, provider => readStoredCredential(provider, authPath));
  const refresh = runtime.refresh.bind(runtime);
  const login = runtime.login.bind(runtime);
  runtime.refresh = async (...args) => {
    try { return await refresh(...args); }
    finally { await redactor.refresh(); }
  };
  runtime.login = async (...args) => {
    try { return await login(...args); }
    finally { await redactor.refresh(); }
  };
  runtime.serializeEvent = redactor.serialize;
  return runtime;
}

export async function initializeDefaultModel(settings, runtime) {
  if (!process.env.DEEPSEEK_API_KEY) return;
  const saved = settings.getGlobalSettings();
  if (saved.defaultProvider !== undefined || saved.defaultModel !== undefined) return;
  const model = runtime.getAvailableSnapshot().find(model => model.provider === "deepseek");
  if (model) await setDefaultModel(settings, runtime, { provider: model.provider, modelId: model.id });
}
