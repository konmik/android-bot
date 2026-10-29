import { Worker } from "node:worker_threads";
import { createInterface } from "node:readline";
import { pathToFileURL } from "node:url";

export function createHost({ input, output, errors, workerUrl = new URL("./worker.mjs", import.meta.url), workerOptions = {} }) {
  const sessions = new Map();
  let closing = false;
  const send = (sessionId, event) => output.write(JSON.stringify({ sessionId, event }) + "\n");
  const lines = createInterface({ input });
  const closeSession = entry => {
    if (entry.closing) return;
    entry.closing = true;
    entry.worker.stdin.end(JSON.stringify({ type: "close" }) + "\n");
    entry.timeout = setTimeout(() => void entry.worker.terminate(), 5000);
  };
  const finished = new Promise(resolve => {
    const finish = () => {
      if (!closing || sessions.size) return;
      lines.close();
      resolve();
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
          const worker = new Worker(workerUrl, {
            ...workerOptions,
            env: { ...process.env, PI_CODING_AGENT_DIR: `/sessions/${sessionId}`, PHONE_OWNER: command.deviceOwner, PHONE_DISPLAY_POLICY: command.displayPolicy, MYBOT_SETTINGS: command.settings ? "1" : "0" },
            stdin: true, stdout: true, stderr: true,
          });
          const entry = { worker, closing: false, fatal: false };
          sessions.set(sessionId, entry);
          createInterface({ input: worker.stdout }).on("line", value => {
            try {
              const event = JSON.parse(value);
              if (event.type === "fatal") entry.fatal = true;
              send(sessionId, event);
            } catch {
              entry.fatal = true;
              send(sessionId, { type: "fatal", error: "Invalid runtime worker response." });
              closeSession(entry);
            }
          });
          worker.stderr.on("data", data => errors.write(data));
          worker.stdin.on("error", () => {});
          worker.on("error", error => {
            entry.fatal = true;
            send(sessionId, { type: "fatal", error: "Runtime worker failed. " + error.message });
          });
          worker.on("exit", code => {
            clearTimeout(entry.timeout);
            sessions.delete(sessionId);
            if (!entry.closing && !entry.fatal) send(sessionId, { type: "fatal", error: `Runtime worker stopped (${code}).` });
            send(sessionId, { type: "closed" });
            finish();
          });
          worker.stdin.write(JSON.stringify({ type: "initialize", cwd: command.cwd }) + "\n");
        } else if (command.type === "command") {
          const entry = sessions.get(sessionId);
          if (!entry || entry.closing) throw new Error("The session is closed.");
          entry.worker.stdin.write(JSON.stringify(command.command) + "\n");
        } else if (command.type === "close") {
          const entry = sessions.get(sessionId);
          if (entry) closeSession(entry);
        } else throw new Error("Unknown host command.");
      } catch (error) {
        send(command?.sessionId, { type: "fatal", error: error.message });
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
  const { initializeDefaultModel } = await import("./models.mjs");
  const { prepareWorkspace } = await import("./workspace.mjs");
  await prepareWorkspace("/workspace", new URL("./workspace/AGENTS.md", import.meta.url));
  await initializeDefaultModel();
  const host = createHost({ input: process.stdin, output: process.stdout, errors: process.stderr });
  process.on("SIGTERM", host.close);
  process.on("SIGINT", host.close);
  await host.finished;
}
