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
  const entry = {
    cwd,
    session,
    activePrompt: undefined,
    finishedPrompt: undefined,
    closed: false,
    unsubscribe: undefined,
  };
  entry.unsubscribe = session.subscribe(event => updateSession(entry, event));
  return entry;
}

async function closeSession(sessions, cwd) {
  const opening = sessions.get(cwd);
  if (!opening) return;
  const entry = await opening.catch(() => undefined);
  if (!entry || sessions.get(cwd) !== opening || entry.activePrompt || !entry.session.isIdle) return;
  sessions.delete(cwd);
  entry.closed = true;
  entry.unsubscribe?.();
  entry.session.dispose();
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

function sessionSnapshot({ session, activePrompt, finishedPrompt }) {
  const partial = session.agent.state.streamingMessage;
  const prompt = activePrompt
    ? { type: activePrompt.cancellation ? "stopping" : "running", id: activePrompt.id }
    : finishedPrompt;
  return {
    sessionId: session.sessionId,
    sessionName: session.sessionManager.getSessionName(),
    sessionFile: session.sessionFile,
    busy: activePrompt !== undefined || !session.isIdle,
    messages: session.messages.map(messageSnapshot),
    partial: partial?.role === "assistant" ? messageSnapshot(partial) : null,
    prompt,
  };
}

function publishSession(entry) {
  send({ type: "session", cwd: entry.cwd, data: sessionSnapshot(entry) });
}

function updateSession(entry, event) {
  if (entry.closed) return;
  const active = entry.activePrompt;
  if (event.type === "message_update") {
    send({ type: "message", cwd: entry.cwd, sessionId: entry.session.sessionId, message: messageSnapshot(event.message) });
  } else if (event.type === "message_end") {
    if (active && event.message.role === "assistant") {
      const { stopReason, errorMessage } = event.message;
      active.error = stopReason === "error" ? errorMessage ?? "The Pi prompt failed." : undefined;
    }
    publishSession(entry);
  } else if (event.type === "compaction_end") {
    publishSession(entry);
  } else if (active && event.type === "agent_settled" && event.aborted) {
    active.error ??= "The Pi prompt was aborted.";
  }
}

function startPrompt(entry, id, message) {
  if (entry.activePrompt || !entry.session.isIdle) throw new Error("A prompt is already running for this Pi session.");
  const active = { id, cancellation: undefined, completion: undefined, error: undefined, outcome: undefined };
  entry.activePrompt = active;
  try {
    publishSession(entry);
    respond({ id, success: true, data: {} });
  } catch (error) {
    entry.activePrompt = undefined;
    throw error;
  }
  active.completion = finishPrompt(entry, active, message);
}

async function finishPrompt(entry, active, message) {
  let error;
  try {
    await entry.session.prompt(message);
    error = active.error;
  } catch (failure) {
    error = errorMessage(failure);
  }
  const outcome = { type: "finished", id: active.id, error };
  active.outcome = outcome;
  const cancellation = active.cancellation;
  if (cancellation && await cancellation.then(() => true, () => false)) outcome.error = undefined;
  entry.finishedPrompt = outcome;
  entry.activePrompt = undefined;
  publishSession(entry);
}

async function cancelPrompt(entry, promptId) {
  const active = entry.activePrompt;
  if (active?.id !== promptId) return;
  if (!active.cancellation) {
    active.cancellation = Promise.resolve().then(() => entry.session.abort());
    publishSession(entry);
  }
  const cancellation = active.cancellation;
  try {
    await cancellation;
  } catch (error) {
    if (!active.outcome && active.cancellation === cancellation) {
      active.cancellation = undefined;
      publishSession(entry);
    }
    throw error;
  }
  await active.completion;
}

async function handleLine(sessions, line) {
  let id;
  try {
    const command = JSON.parse(line);
    id = command?.id;
    if (typeof id !== "string") return;
    const { type, cwd, message, promptId } = command;
    if (type !== "get_state" && type !== "prompt" && type !== "cancel_prompt" && type !== "close_session") {
      throw new Error("Unknown Pi command.");
    }
    if (typeof cwd !== "string" || !cwd.startsWith("/projects/")) {
      throw new Error("Invalid chat working directory.");
    }

    if (type === "prompt") {
      if (typeof message !== "string" || !message.trim()) throw new Error("The Pi prompt is empty.");
      startPrompt(await getSession(sessions, cwd), id, message);
      return;
    }
    if (type === "cancel_prompt") {
      if (typeof promptId !== "string" || !promptId) throw new Error("Invalid Pi prompt ID.");
      const entry = await sessions.get(cwd);
      if (entry) await cancelPrompt(entry, promptId);
      respond({ id, success: true, data: {} });
      return;
    }
    if (type === "close_session") {
      await closeSession(sessions, cwd);
      respond({ id, success: true, data: {} });
      return;
    }
    const entry = await getSession(sessions, cwd);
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
