import { createEventRedactor } from "./redact.mjs";

export function defaultModel(settings) {
  const provider = settings.getDefaultProvider();
  const modelId = settings.getDefaultModel();
  return provider && modelId ? { provider, modelId } : null;
}

export async function flushSettings(settings) {
  try {
    await settings.flush();
    if (settings.drainErrors().length) throw new Error("Could not save model settings.");
  } catch (error) {
    await settings.reload();
    throw error;
  }
}

export function modelThinkingLevel(settings, model, thinking) {
  const level = settings.getModelThinkingLevel(model.provider, model.id) ?? settings.getDefaultThinkingLevel() ?? "off";
  return thinking.clampThinkingLevel(model, level);
}

export function defaultModelEffort(settings, runtime, thinking) {
  const ref = defaultModel(settings);
  const model = ref && runtime.getAvailableSnapshot().find(model => model.provider === ref.provider && model.id === ref.modelId);
  return model ? { model: ref, supportedLevels: thinking.getSupportedThinkingLevels(model), level: modelThinkingLevel(settings, model, thinking) } : null;
}

export async function setDefaultModel(settings, runtime, model, thinking) {
  await settings.reload();
  const selected = runtime.getModel(model.provider, model.modelId);
  if (!selected) throw new Error("The selected model is unavailable.");
  const previous = defaultModelEffort(settings, runtime, thinking);
  const previousLevel = settings.getModelThinkingLevel(model.provider, model.modelId);
  const level = thinking.clampThinkingLevel(selected,
    previousLevel ?? previous?.level ?? settings.getDefaultThinkingLevel() ?? "off");
  settings.setModelThinkingLevel(model.provider, model.modelId, level);
  settings.setDefaultModelAndProvider(model.provider, model.modelId);
  try {
    await flushSettings(settings);
  } catch (error) {
    const saved = defaultModel(settings);
    if (saved?.provider === model.provider && saved?.modelId === model.modelId &&
        settings.getModelThinkingLevel(model.provider, model.modelId) === level) return;
    if (settings.getModelThinkingLevel(model.provider, model.modelId) !== previousLevel) {
      if (previousLevel === undefined) settings.removeModelThinkingLevel(model.provider, model.modelId);
      else settings.setModelThinkingLevel(model.provider, model.modelId, previousLevel);
      await flushSettings(settings);
    }
    throw error;
  }
}

export async function setModelEffort(settings, runtime, ref, level, thinking) {
  await settings.reload();
  const model = runtime.getModel(ref.provider, ref.modelId);
  if (!model) throw new Error("The selected model is unavailable.");
  if (!thinking.getSupportedThinkingLevels(model).includes(level)) throw new Error("The selected effort is not supported by this model.");
  settings.setModelThinkingLevel(ref.provider, ref.modelId, level);
  await flushSettings(settings);
}

export async function createModelRuntime({ ModelRuntime, readStoredCredential }) {
  const authPath = "/credentials/auth.json";
  const runtime = await ModelRuntime.create({ authPath, modelsPath: "/credentials/models.json", modelsStorePath: "/credentials/models-store.json" });
  const supportsImages = model => model.input.includes("image");
  const getModels = runtime.getModels.bind(runtime);
  const getModel = runtime.getModel.bind(runtime);
  const getAvailable = runtime.getAvailable.bind(runtime);
  const getAvailableSnapshot = runtime.getAvailableSnapshot.bind(runtime);
  runtime.getModelName = (provider, modelId) => getModel(provider, modelId)?.name;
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
  const logout = typeof runtime.logout === "function" ? runtime.logout.bind(runtime) : null;
  runtime.refresh = async (...args) => {
    try { return await refresh(...args); }
    finally { await redactor.refresh(); }
  };
  runtime.login = async (...args) => {
    try { return await login(...args); }
    finally { await redactor.refresh(); }
  };
  if (logout) {
    runtime.logout = async (...args) => {
      try { return await logout(...args); }
      finally { await redactor.refresh(); }
    };
  }
  runtime.serializeEvent = redactor.serialize;
  return runtime;
}

export async function initializeDefaultModel(settings, runtime, thinking) {
  if (!process.env.DEEPSEEK_API_KEY) return;
  const saved = settings.getGlobalSettings();
  if (saved.defaultProvider !== undefined || saved.defaultModel !== undefined) return;
  const model = runtime.getAvailableSnapshot().find(model => model.provider === "deepseek");
  if (model) await setDefaultModel(settings, runtime, { provider: model.provider, modelId: model.id }, thinking);
}
