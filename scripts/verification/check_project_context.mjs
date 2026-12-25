import assert from "node:assert/strict";
import { mkdtemp, mkdir, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { setTimeout as delay } from "node:timers/promises";
import { mock } from "node:test";
import { createModels, fauxProvider, fauxAssistantMessage, fauxText, getCurrentSystemPrompt, getSupportedThinkingLevels, clampThinkingLevel } from "@earendil-works/pi-ai";
import { SettingsManager } from "@earendil-works/pi-coding-agent";
import { defineExtension, GenerationTask, hook } from "@earendil-works/pi-durable";

const runtimeDirectory = process.env.MYBOT_RUNTIME_DIR ?? fileURLToPath(new URL("../runtime/environment/", import.meta.url));
const { openConversation } = await import(pathToFileURL(join(runtimeDirectory, "durable.mjs")));
const { ConversationCommands } = await import(pathToFileURL(join(runtimeDirectory, "session.mjs")));
const { SessionImages } = await import(pathToFileURL(join(runtimeDirectory, "images.mjs")));
const { setDefaultModel } = await import(pathToFileURL(join(runtimeDirectory, "models.mjs")));

const directory = await mkdtemp(join(tmpdir(), "com.zoffl.android.bot-project-context-"));
const cwd = join(directory, "project");
const originalAgentDirectory = process.env.PI_CODING_AGENT_DIR;
process.env.PI_CODING_AGENT_DIR = join(directory, "agent");
const markers = {
  parent: "PROJECT_CONTEXT_PARENT_802bc69a",
  created: "PROJECT_CONTEXT_CREATED_802bc69a",
  edited: "PROJECT_CONTEXT_EDITED_802bc69a",
  reopened: "PROJECT_CONTEXT_REOPENED_802bc69a",
};
const prompts = [];
const reports = [];
const responses = [];
const failures = [];
const thinking = { getSupportedThinkingLevels, clampThinkingLevel };
const faux = fauxProvider({ models: [
  { id: "old-default", name: "Old default" },
  { id: "new-default", name: "New default", reasoning: true },
] });
const models = createModels();
models.setProvider(faux.provider);
models.getAvailableSnapshot = () => faux.models;
models.getModelName = (provider, modelId) => models.getModel(provider, modelId)?.name;
models.refresh = mock.fn(async () => {});
const [oldModel, newModel] = faux.models;
let settings;
const inspection = defineExtension({
  name: "verify-project-context",
  hooks: [hook(GenerationTask, {
    beforeRequest: ({ messages }) => {
      prompts.push(getCurrentSystemPrompt(messages));
    },
  })],
});
let durable;
let commands;
let commandId = 0;

async function open() {
  durable = await openConversation({ cwd, sessionDir: process.env.PI_CODING_AGENT_DIR, settings, modelRuntime: models, thinking, extensions: [inspection], onReport: report => reports.push(report) });
  commands = new ConversationCommands(durable, new SessionImages(directory), models, response => responses.push(response), error => failures.push(error), thinking);
  await durable.resume();
}

async function command(type) {
  const id = String(++commandId);
  await commands.command({ id, type, ...(type === "prompt" ? { message: "Reply with OK." } : {}) });
  const response = responses.find(item => item.id === id);
  if (!response?.success) throw new Error(response?.error ?? `${type} did not respond`);
}

async function check(name, present, absent) {
  const count = prompts.length;
  faux.setResponses([fauxAssistantMessage([fauxText("OK")])]);
  await command("prompt");
  const deadline = Date.now() + 20000;
  while (prompts.length === count || (await commands.publish()).data.isBusy) {
    if (Date.now() >= deadline) throw new Error(`${name} timed out ${JSON.stringify(reports)}`);
    if (failures.length) throw failures[0];
    await delay(10);
  }
  const prompt = prompts.at(-1) ?? "";
  const missing = present.filter(marker => !prompt.includes(marker));
  const stale = absent.filter(marker => prompt.includes(marker));
  const error = (await commands.publish()).error;
  const passed = prompts.length === count + 1 && !missing.length && !stale.length && !error;
  console.log(`${passed ? "PASS" : "FAIL"} ${name}${passed ? "" : ` missing=${JSON.stringify(missing)} stale=${JSON.stringify(stale)} error=${JSON.stringify(error)}`}`);
  if (!passed) process.exitCode = 1;
}

try {
  await mkdir(cwd);
  await mkdir(process.env.PI_CODING_AGENT_DIR);
  const savedSettings = SettingsManager.create(cwd, process.env.PI_CODING_AGENT_DIR, { projectTrusted: true });
  savedSettings.setRetryEnabled(false);
  savedSettings.setCompactionEnabled(false);
  await savedSettings.flush();
  const oldDefault = { provider: oldModel.provider, modelId: oldModel.id };
  const newDefault = { provider: newModel.provider, modelId: newModel.id };
  await setDefaultModel(savedSettings, models, oldDefault, thinking);
  settings = SettingsManager.create(cwd, process.env.PI_CODING_AGENT_DIR, { projectTrusted: true });
  await writeFile(join(directory, "AGENTS.md"), markers.parent);
  await open();
  await check("initial-context-absent", [markers.parent], [markers.created, markers.edited, markers.reopened]);
  await writeFile(join(cwd, "AGENTS.md"), markers.created);
  await check("created-context-cached", [markers.parent], [markers.created, markers.edited]);
  savedSettings.setModelThinkingLevel(newModel.provider, newModel.id, "high");
  await savedSettings.flush();
  await setDefaultModel(savedSettings, models, newDefault, thinking);
  assert.deepEqual((await commands.publish()).data.model, oldDefault);
  await command("clear");
  const cleared = responses.at(-2).data;
  assert.deepEqual(cleared.messages, []);
  assert.deepEqual(cleared.model, newDefault, "Clear must publish the newly selected default model");
  assert.equal(cleared.modelName, "New default");
  assert.equal(cleared.thinkingLevel, "high");
  console.log("PASS clear-uses-current-default-model-and-effort");
  await check("clear-loads-created-context", [markers.parent, markers.created], [markers.edited]);
  await writeFile(join(cwd, "AGENTS.md"), markers.edited);
  await check("edited-context-cached", [markers.parent, markers.created], [markers.edited]);
  await command("clear");
  await check("clear-loads-edited-context", [markers.parent, markers.edited], [markers.created]);
  await writeFile(join(cwd, "AGENTS.md"), markers.reopened);
  await commands.close();
  await durable.close();
  durable = undefined;
  await open();
  await check("reopen-loads-latest-context", [markers.parent, markers.reopened], [markers.created, markers.edited]);
} catch (error) {
  console.log(`FAIL verification ${error.stack ?? error}`);
  process.exitCode = 1;
} finally {
  await commands?.close();
  try {
    await durable?.close();
  } finally {
    if (originalAgentDirectory === undefined) delete process.env.PI_CODING_AGENT_DIR;
    else process.env.PI_CODING_AGENT_DIR = originalAgentDirectory;
    await rm(directory, { recursive: true, force: true });
  }
}
