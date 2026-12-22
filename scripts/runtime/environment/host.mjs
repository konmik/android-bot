import { createInterface } from "node:readline";
import { pathToFileURL } from "node:url";
import { redact } from "./redact.mjs";

function errorMessage(error) {
  return error instanceof Error ? error.message : String(error);
}

let settingsDeps;
let conversationDeps;
let compileCacheFlushed = false;

const loadSettingsDeps = () => (settingsDeps ??= Promise.all([
  import("node:module"),
  import("@earendil-works/pi-coding-agent"),
  import("@earendil-works/pi-ai"),
  import("./settings.mjs"),
]).then(([
  { flushCompileCache },
  { ModelRuntime, readStoredCredential, SettingsManager, resolveModelScopeWithDiagnostics },
  { getSupportedThinkingLevels, clampThinkingLevel },
  { createSettingsSession },
]) => ({
  flushCompileCache, ModelRuntime, readStoredCredential, SettingsManager, resolveModelScopeWithDiagnostics, createSettingsSession,
  thinking: { getSupportedThinkingLevels, clampThinkingLevel },
})).catch(error => { settingsDeps = undefined; throw error; }));

const loadConversationDeps = () => (conversationDeps ??= Promise.all([
  import("@earendil-works/pi-coding-agent"),
  import("@earendil-works/pi-ai"),
  import("typebox"),
  import("@earendil-works/pi-durable"),
  import("./.agents/skills/device-control/scripts/control.mjs"),
  import("./extensions/prompt-sections/index.mjs").then(module => module.createPromptSections()),
  import("./images.mjs"),
  import("./session.mjs"),
  import("./durable.mjs"),
  import("./phone.mjs"),
  import("./models.mjs"),
]).then(([
  { ModelRuntime, readStoredCredential, SettingsManager },
  { getSupportedThinkingLevels, clampThinkingLevel },
  { Type },
  { defineExtension, defineTool, hook, GenerationTask },
  { request },
  promptSections,
  { SessionImages },
  { ConversationCommands },
  { openConversation },
  { createPhoneExtension },
  { createModelRuntime },
]) => ({
  ModelRuntime, readStoredCredential, SettingsManager, Type, defineExtension, defineTool, hook, GenerationTask,
  request, promptSections, SessionImages, ConversationCommands, openConversation, createPhoneExtension, createModelRuntime,
  thinking: { getSupportedThinkingLevels, clampThinkingLevel },
})).catch(error => { conversationDeps = undefined; throw error; }));

function openSettingsSession({ cwd, send, fail }) {
  let session;
  let closing = false;
  let closePromise;
  const queued = [];
  const ready = loadSettingsDeps().then(async deps => {
    if (closing) return;
    const emit = (event, serialize) => {
      if (!compileCacheFlushed && event.type === "response" && event.success) {
        compileCacheFlushed = true;
        deps.flushCompileCache?.();
      }
      send(event, serialize);
    };
    const created = await deps.createSettingsSession(emit, { ...deps, cwd });
    if (closing) {
      await created.close();
      return;
    }
    session = created;
    for (const cmd of queued.splice(0)) void session.command(cmd);
  }).catch(error => { if (!closing) fail(errorMessage(error)); });
  return {
    command(cmd) {
      if (closing) return;
      if (session) return session.command(cmd);
      queued.push(cmd);
    },
    close() {
      closing = true;
      queued.length = 0;
      return (closePromise ??= (async () => {
        await ready;
        await session?.close();
      })());
    },
  };
}

function openConversationSession({ sessionId, cwd, deviceOwner, displayPolicy, send, fail }) {
  const sessionDir = `/sessions/${sessionId}`;
  const shellEnv = { PI_CODING_AGENT_DIR: sessionDir, PHONE_OWNER: deviceOwner, PHONE_DISPLAY_POLICY: displayPolicy };
  let encode = redact;
  let modelRuntime;
  let durable;
  let commands;
  let closing = false;
  let closePromise;
  const emit = (event, serialize = encode) => send(event, serialize);
  const stopWithError = message => { if (!closing) fail(message); };
  let queue = Promise.resolve().then(async () => {
    const deps = await loadConversationDeps();
    if (closing) return;
    const settings = deps.SettingsManager.create(cwd, "/credentials");
    settings.setSkillPaths([...new Set([...settings.getSkillPaths(), "/opt/mybot/.agents/skills"])]);
    await settings.flush();
    if (closing) return;
    modelRuntime = await deps.createModelRuntime(deps);
    if (closing) return;
    encode = modelRuntime.serializeEvent;
    durable = await deps.openConversation({
      cwd, sessionDir, shellEnv, settings, modelRuntime, thinking: deps.thinking,
      extensions: [
        deps.createPhoneExtension({
          ...deps,
          request: (input, options) => deps.request(input, { ...options, owner: deviceOwner }),
          displayPolicy,
        }),
        deps.promptSections,
      ],
    });
    if (closing) return;
    commands = new deps.ConversationCommands(
      durable, new deps.SessionImages(sessionDir), modelRuntime, emit,
      error => stopWithError("Could not observe the submitted input. " + error.message),
      deps.thinking,
    );
    durable.view.start(async call => {
      if (closing || call.kind !== "value") return;
      try { await commands.publish(); }
      catch (error) { stopWithError("Could not publish the session. " + error.message); }
    });
    void durable.closed.then(result => {
      if (result.kind !== "failed" || closing) return;
      stopWithError("The session storage failed. " + result.error.message);
    });
    durable.resume();
    emit({ type: "ready" });
    await commands.publish();
  }).catch(error => stopWithError("Runtime session operation failed. " + errorMessage(error)));
  return {
    command(cmd) {
      if (closing) return;
      queue = queue.then(async () => {
        if (closing) return;
        if (!commands) throw new Error("Not ready");
        await commands.command(cmd);
      }).catch(error => stopWithError("Runtime session operation failed. " + errorMessage(error)));
    },
    close() {
      closing = true;
      return (closePromise ??= (async () => {
        await queue;
        let primaryError;
        try { await commands?.close(); } catch (error) { primaryError ??= error; }
        try { await durable?.close(); } catch (error) { primaryError ??= error; }
        try { await modelRuntime?.dispose(); } catch (error) { primaryError ??= error; }
        if (primaryError !== undefined) throw primaryError;
      })());
    },
  };
}

function openRuntimeSession(options) {
  return options.settings ? openSettingsSession(options) : openConversationSession(options);
}

export function createHost({ input, output, openSession = openRuntimeSession }) {
  const sessions = new Map();
  let closing = false;
  const write = (sessionId, event, serialize = redact) => output.write(serialize({ sessionId, event }) + "\n");
  const lines = createInterface({ input });
  const finished = new Promise(resolve => {
    const finish = () => {
      if (!closing || sessions.size) return;
      lines.close();
      resolve();
    };
    const reportFatal = (entry, message) => {
      if (entry.fatalReported) return;
      entry.fatalReported = true;
      write(entry.sessionId, { type: "fatal", error: message });
    };
    const closeSession = entry => {
      if (entry.phase !== "running") return;
      entry.phase = "closing";
      Promise.resolve()
        .then(() => entry.session.close())
        .catch(error => reportFatal(entry, errorMessage(error)))
        .finally(() => {
          entry.phase = "closed";
          if (sessions.get(entry.sessionId) === entry) sessions.delete(entry.sessionId);
          write(entry.sessionId, { type: "closed" });
          finish();
        });
    };
    const failSession = (entry, message) => {
      if (entry.phase !== "running") return;
      reportFatal(entry, message);
      closeSession(entry);
    };
    lines.on("line", line => {
      let command;
      try {
        command = JSON.parse(line);
        if (closing) throw new Error("The agent host is closing.");
        if (typeof command.sessionId !== "string") throw new Error("Missing session ID.");
        const { sessionId } = command;
        if (command.type === "open") {
          if (!/^[0-9a-f-]{36}$/.test(sessionId) || sessions.has(sessionId)) throw new Error("Invalid or duplicate session ID.");
          if (!["PhysicalAllowed", "VirtualOnly"].includes(command.displayPolicy)) throw new Error("Invalid display policy.");
          const entry = { sessionId, phase: "running", fatalReported: false, session: null };
          const send = (event, serialize) => {
            if (entry.phase === "closed") return;
            if (event.type === "fatal" && entry.phase === "running") entry.fatalReported = true;
            write(sessionId, event, serialize);
          };
          entry.session = openSession({
            sessionId,
            cwd: command.cwd,
            deviceOwner: command.deviceOwner,
            displayPolicy: command.displayPolicy,
            settings: Boolean(command.settings),
            send,
            fail: message => failSession(entry, message),
          });
          sessions.set(sessionId, entry);
        } else if (command.type === "command") {
          const entry = sessions.get(sessionId);
          if (!entry || entry.phase !== "running") throw new Error("The session is closed.");
          try {
            Promise.resolve(entry.session.command(command.command)).catch(error => failSession(entry, errorMessage(error)));
          } catch (error) {
            failSession(entry, errorMessage(error));
          }
        } else if (command.type === "close") {
          const entry = sessions.get(sessionId);
          if (entry) closeSession(entry);
        } else throw new Error("Unknown host command.");
      } catch (error) {
        write(command?.sessionId, { type: "fatal", error: errorMessage(error) });
        if (command?.type === "open" && typeof command.sessionId === "string" && !sessions.has(command.sessionId)) {
          write(command.sessionId, { type: "closed" });
        }
      }
    });
    lines.on("close", () => {
      closing = true;
      for (const entry of sessions.values()) closeSession(entry);
      finish();
    });
  });
  return { finished, close: () => lines.close() };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  console.log = console.info = console.warn = console.error = () => {};
  const { prepareWorkspace } = await import("./workspace.mjs");
  await prepareWorkspace("/workspace", new URL("./workspace/AGENTS.md", import.meta.url));
  const host = createHost({ input: process.stdin, output: process.stdout });
  process.on("SIGTERM", host.close);
  process.on("SIGINT", host.close);
  await host.finished;
}
