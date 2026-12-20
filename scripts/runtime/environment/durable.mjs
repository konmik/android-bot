import { createHash, randomUUID } from "node:crypto";
import { mkdir, readdir, readFile } from "node:fs/promises";
import { createRequire } from "node:module";
import { join } from "node:path";
import { BACKGROUND_CONTEXT } from "@earendil-works/chord/context";
import { Type } from "typebox";
import { DefaultResourceLoader, formatSkillsForPrompt, getDocsPath } from "@earendil-works/pi-coding-agent";
import { AssistantEntry, configure, createRegistry, defineExtension, defineTool, Harness, section } from "@earendil-works/pi-durable";
import { NodeExecutionEnv } from "@earendil-works/pi-durable/env/node";
import { fitImages } from "@earendil-works/pi-durable/images/fit";
import { createPiImages } from "@earendil-works/pi-durable/images/pi-images";
import { createCodingTools, imageLimits } from "@earendil-works/pi-durable/tools";
import { openNodeSqliteStorage } from "@earendil-works/pi-durable/storage/sqlite/node";
import { compileImages } from "@earendil-works/pi-images";
import { defaultModel, modelThinkingLevel } from "./models.mjs";

function createLazyImageProcessor() {
  let processor;
  return {
    prepare(bytes, mimeType, limits) {
      if (!processor) {
        let created;
        const module = readFile(createRequire(import.meta.url).resolve("@earendil-works/pi-images/pi-images.wasm"))
          .then(compileImages)
          .catch(error => {
            if (processor === created) processor = undefined;
            throw error;
          });
        created = createPiImages(module);
        processor = created;
      }
      return processor.prepare(bytes, mimeType, limits);
    },
  };
}

function subagentExtension() {
  const extension = defineExtension({
    name: "subagent",
    tools: [defineTool({
      name: "subagent",
      description: "Delegate a self-contained task to a subagent and receive its answer.",
      parameters: Type.Object({ task: Type.String() }),
      replay: "safe",
      execute: async ({ task }, api, context) => {
        const extensions = (await api.agent(context)).extensions.filter(item => item.name !== extension.name);
        const id = await api.commit(async tx => {
          const owned = (await tx.scanConversations({ ownerTaskId: api.taskId }, 1)).items[0];
          if (owned) return owned.id;
          const created = await tx.createConversation({ ownership: { kind: "task", taskId: api.taskId } });
          await configure(tx, created.id, { extensions });
          return created.id;
        }, context);
        await api.details({ conversationId: id }, context);
        const child = await api.conversation(id, context);
        if (!child) throw new Error("The subagent conversation is unavailable.");
        const settled = await (await child.submit({ type: "input", content: task, requestId: `subagent:${api.taskId}` }, context)).wait(context);
        if (settled.status !== "done" || settled.type !== "input") throw new Error(`The subagent did not finish its task (${settled.status}).`);
        const entry = await api.commit(tx => tx.entry(AssistantEntry, settled.answer), context);
        const answer = entry?.model?.findLast(message => message.role === "assistant");
        if (!answer) throw new Error("The subagent finished without an answer.");
        return { output: answer.content.filter(block => block.type === "text" || block.type === "image") };
      },
    })],
  });
  return extension;
}

function promptExtension(loader) {
  return defineExtension({
    name: "mybot-prompt",
    sections: [
      section("preamble", () => loader.getSystemPrompt() ?? "", { tag: false }),
      section("tools", ({ agent }) => agent.tools.map(tool => `${tool.name}: ${tool.description}`).join("\n")),
      section("rules", () => loader.getAppendSystemPrompt().join("\n\n")),
      section("docs", () => getDocsPath()),
      section("project_context", () => loader.getAgentsFiles().agentsFiles.map(file => `${file.path}\n${file.content}`).join("\n\n")),
      section("skills", () => formatSkillsForPrompt(loader.getSkills().skills)),
      section("cwd", ({ agent }) => agent.cwd),
    ],
  });
}

export async function openConversation({ cwd, sessionDir, shellEnv, settings, modelRuntime, thinking, extensions, onReport }) {
  function agentConfiguration(selected) {
    return {
      ...(selected ? { model: { provider: selected.provider, modelId: selected.id } } : {}),
      thinkingLevel: selected ? modelThinkingLevel(settings, selected, thinking) : settings.getDefaultThinkingLevel() ?? "off",
    };
  }

  async function resolveDefaultAgent(preferred) {
    const findSelectedModel = () => modelRuntime.getAvailableSnapshot().find(model =>
      model.provider === preferred.provider && model.id === preferred.modelId);
    let selected = findSelectedModel();
    if (!selected) {
      const signal = AbortSignal.timeout(15_000);
      const unavailable = `The saved default model ${preferred.provider}/${preferred.modelId} is unavailable.`;
      try {
        await modelRuntime.refresh({ providers: [preferred.provider], signal });
      } catch (error) {
        throw new Error(unavailable, { cause: error });
      }
      selected = findSelectedModel();
      if (!selected) throw new Error(unavailable);
    }
    return agentConfiguration(selected);
  }

  const context = BACKGROUND_CONTEXT;
  const root = join(sessionDir, "experimental", "durable-sessions", createHash("sha256").update(cwd).digest("hex").slice(0, 24));
  await mkdir(root, { recursive: true });
  const existing = (await readdir(root, { withFileTypes: true })).filter(entry => entry.isDirectory() && /^\d{13}-[0-9a-f-]{36}$/.test(entry.name)).map(entry => entry.name).sort();
  const directory = join(root, existing.at(-1) ?? `${Date.now()}-${randomUUID()}`);
  await mkdir(directory, { recursive: true });
  const loader = new DefaultResourceLoader({ cwd, agentDir: sessionDir, settingsManager: settings, noExtensions: true });
  await loader.reload();
  const images = createLazyImageProcessor();
  const registry = createRegistry();
  const installed = [createCodingTools({ images }), promptExtension(loader), subagentExtension(), ...extensions];
  for (const extension of installed) registry.install(extension);
  const environments = new Map();
  const storage = await openNodeSqliteStorage(join(directory, "session.sqlite"));
  let harness;
  let view;
  try {
    harness = await Harness.open(storage, {
      models: modelRuntime, registry, onReport,
      env: ({ cwd: current }) => {
        const directory = current ?? cwd;
        if (!environments.has(directory)) environments.set(directory, new NodeExecutionEnv({ cwd: directory, shellEnv }));
        return environments.get(directory);
      },
      settings: {
        get stream() { return settings.getProviderRetrySettings(); },
        get retry() { return settings.getRetrySettings(); },
        get compaction() {
          return { ...settings.getCompactionSettings(), modelOverrides: settings.getSettings().compaction?.modelOverrides };
        },
        get steeringMode() { return settings.getSteeringMode(); },
        get followUpMode() { return settings.getFollowUpMode(); },
      },
    }, context);
    const preferred = defaultModel(settings);
    const initialModel = preferred ? undefined : modelRuntime.getAvailableSnapshot()[0];
    const conversation = await harness.root(context, { agent: { cwd, ...agentConfiguration(initialModel) } });
    view = await conversation.watch(context);
    const { docs, entries } = view.value;
    const live = docs["pi.live"];
    let agent = { extensions: installed };
    if (preferred && live?.run === undefined && !live?.compactions?.length && !docs["pi.inbox"]?.items?.length) {
      const last = entries.at(-1);
      const activeEntries = last ? (await conversation.context(context, { at: last.id })).entries : [];
      if (!activeEntries.some(entry => entry.model?.length)) {
        agent = { ...agent, ...await resolveDefaultAgent(preferred) };
      }
    }
    await conversation.configure(agent, context);
    return {
      conversation, view, context, settings, closed: harness.closed,
      async fitPromptImages(content, model) {
        const fitted = await fitImages(content, imageLimits(model), images);
        if (fitted.kind !== "fitted") return content;
        return fitted.notes.length ? [...fitted.content, { type: "text", text: fitted.notes.join("\n") }] : fitted.content;
      },
      resume: () => harness.resume(),
      reset: async () => {
        await settings.reload();
        await modelRuntime.refresh({ allowNetwork: false });
        await loader.reload();
        const preferred = defaultModel(settings);
        const agent = preferred && await resolveDefaultAgent(preferred);
        await conversation.reset(undefined, context);
        if (agent) await conversation.configure(agent, context);
      },
      close: async () => {
        try {
          await view.stop();
          await harness.close(context);
        } finally {
          await Promise.all([...environments.values()].map(env => env.cleanup(context)));
        }
      },
    };
  } catch (error) {
    await view?.stop();
    if (harness) await harness.close(context);
    else await storage.close(context);
    await Promise.all([...environments.values()].map(env => env.cleanup(context)));
    throw error;
  }
}
