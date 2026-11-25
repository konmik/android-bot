import {
  createAgentSessionFromServices,
  createAgentSessionServices,
  SessionManager,
  SettingsManager,
} from "@earendil-works/pi-coding-agent";

async function openSession(cwd) {
  const services = await createAgentSessionServices({
    cwd,
    settingsManager: SettingsManager.inMemory(),
    resourceLoaderOptions: { noExtensions: true },
  });
  const saved = (await SessionManager.list(cwd)).find(entry => entry.cwd === cwd);
  const sessionManager = saved ? SessionManager.open(saved.path) : SessionManager.create(cwd);
  const { session } = await createAgentSessionFromServices({
    services,
    sessionManager,
  });
  const entry = { cwd, session, running: false, error: undefined };
  session.subscribe(event => updateSession(entry, event));
  return entry;
}

function getSession(sessions, cwd) {
  const current = sessions.get(cwd);
  if (current) return current;

  const opening = openSession(cwd).catch(error => {
    sessions.delete(cwd);
    throw error;
  });
  sessions.set(cwd, opening);
  return opening;
}

function send(record) {
  process.stdout.write(JSON.stringify(record) + "\n");
}

function respond(reply) {
  send({ type: "response", ...reply });
}

function errorMessage(error) {
  return error instanceof Error ? error.message : String(error);
}

function messageSnapshot(message) {
  const { role, timestamp, stopReason, errorMessage, toolCallId, toolName, isError } = message;
  const content = message.content ?? message.summary;
  return {
    role, timestamp, stopReason, errorMessage, toolCallId, toolName, isError,
    content: typeof content === "string" ? [{ type: "text", text: content }] : content ?? [],
  };
}

function sessionSnapshot({ session, running }) {
  const partial = session.agent.state.streamingMessage;
  return {
    sessionId: session.sessionId,
    sessionName: session.sessionManager.getSessionName(),
    sessionFile: session.sessionFile,
    busy: running || !session.isIdle,
    messages: session.messages.map(messageSnapshot),
    partial: partial?.role === "assistant" ? messageSnapshot(partial) : null,
  };
}

function publishSession(entry) {
  send({ type: "session", cwd: entry.cwd, data: sessionSnapshot(entry) });
}

function updateSession(entry, event) {
  if (event.type === "message_update") {
    send({ type: "message", cwd: entry.cwd, sessionId: entry.session.sessionId, message: messageSnapshot(event.message) });
  } else if (event.type === "message_end") {
    if (event.message.role === "assistant") {
      const { stopReason, errorMessage } = event.message;
      entry.error = stopReason === "error" ? errorMessage ?? "The Pi prompt failed." : undefined;
    }
    publishSession(entry);
  } else if (event.type === "compaction_end") {
    publishSession(entry);
  } else if (event.type === "agent_settled" && event.aborted) {
    entry.error ??= "The Pi prompt was aborted.";
  }
}

async function prompt(entry, message) {
  if (entry.running || !entry.session.isIdle) throw new Error("A prompt is already running for this Pi session.");
  entry.running = true;
  entry.error = undefined;
  try {
    publishSession(entry);
    await entry.session.prompt(message);
    if (entry.error !== undefined) throw new Error(entry.error);
  } finally {
    entry.running = false;
    publishSession(entry);
  }
}

async function handleLine(sessions, line) {
  let id;
  try {
    const command = JSON.parse(line);
    id = command?.id;
    if (typeof id !== "string") return;
    const { type, cwd, message } = command;
    if (type !== "get_state" && type !== "prompt") throw new Error("Unknown Pi command.");
    if (typeof cwd !== "string" || !cwd.startsWith("/projects/")) {
      throw new Error("Invalid chat working directory.");
    }

    const entry = await getSession(sessions, cwd);
    if (type === "prompt") {
      if (typeof message !== "string" || !message.trim()) throw new Error("The Pi prompt is empty.");
      await prompt(entry, message);
      respond({ id, success: true, data: {} });
      return;
    }
    respond({ id, success: true, data: sessionSnapshot(entry) });
  } catch (error) {
    if (typeof id === "string") {
      respond({ id, success: false, error: errorMessage(error) });
    }
  }
}

async function runHost() {
  const sessions = new Map();
  send({ type: "ready" });
  let pendingInput = "";
  for await (const chunk of process.stdin.setEncoding("utf8")) {
    const lines = (pendingInput + chunk).split("\n");
    pendingInput = lines.pop();
    for (const line of lines) void handleLine(sessions, line);
  }
  if (pendingInput) void handleLine(sessions, pendingInput);
  for (const result of await Promise.allSettled(sessions.values())) {
    if (result.status === "fulfilled") result.value.session.dispose();
  }
}

await runHost();
