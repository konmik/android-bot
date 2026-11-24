import { once } from "node:events";
import { createInterface } from "node:readline";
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
  return session;
}

const sessions = new Map();

function getSession(cwd) {
  const current = sessions.get(cwd);
  if (current) return current;

  const opening = openSession(cwd).catch(error => {
    sessions.delete(cwd);
    throw error;
  });
  sessions.set(cwd, opening);
  return opening;
}

function respond(reply) {
  process.stdout.write(JSON.stringify({ type: "response", ...reply }) + "\n");
}

async function handleLine(line) {
  let id;
  try {
    const command = JSON.parse(line);
    id = command?.id;
    if (typeof id !== "string") return;
    const { type, cwd } = command;
    if (type !== "get_state") throw new Error("Unknown Pi command.");
    if (typeof cwd !== "string" || !cwd.startsWith("/projects/")) {
      throw new Error("Invalid chat working directory.");
    }

    const session = await getSession(cwd);
    respond({
      id,
      success: true,
      data: {
        sessionId: session.sessionId,
        sessionName: session.sessionManager.getSessionName(),
        sessionFile: session.sessionFile,
      },
    });
  } catch (error) {
    if (typeof id === "string") {
      respond({ id, success: false, error: error instanceof Error ? error.message : String(error) });
    }
  }
}

const lines = createInterface({ input: process.stdin, crlfDelay: Infinity });
lines.on("line", line => void handleLine(line));
await once(lines, "close");
for (const result of await Promise.allSettled(sessions.values())) {
  if (result.status === "fulfilled") result.value.dispose();
}
