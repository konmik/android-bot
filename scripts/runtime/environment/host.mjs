import { Worker } from "node:worker_threads";
import { createInterface } from "node:readline";
import { pathToFileURL } from "node:url";

function transitionSession(state, event) {
  if (state.phase === "exited") return { state, actions: [] };
  switch (event.type) {
    case "command":
      return { state, actions: [{ type: state.phase === "running" ? "write" : "reject", command: event.command }] };
    case "close":
      return state.phase === "running"
        ? { state: { phase: "closing" }, actions: [{ type: "closeInput" }] }
        : { state, actions: [] };
    case "output":
      return {
        state: event.value.type === "fatal" && state.phase === "running" ? { ...state, fatalReported: true } : state,
        actions: [{ type: "send", event: event.value }],
      };
    case "invalidOutput": {
      const closing = transitionSession(state, { type: "close" });
      return { state: closing.state, actions: [{ type: "send", event: { type: "fatal", error: "Invalid runtime worker response." } }, ...closing.actions] };
    }
    case "error":
      return {
        state: state.phase === "running" ? { ...state, fatalReported: true } : state,
        actions: [{ type: "send", event: { type: "fatal", error: "Runtime worker failed. " + event.message } }],
      };
    case "timeout":
      return { state, actions: state.phase === "closing" ? [{ type: "terminate" }] : [] };
    case "exit":
      return {
        state: { phase: "exited" },
        actions: [
          { type: "release" },
          ...(state.phase === "running" && !state.fatalReported
            ? [{ type: "send", event: { type: "fatal", error: `Runtime worker stopped (${event.code}).` } }]
            : []),
          { type: "send", event: { type: "closed" } },
          { type: "finish" },
        ],
      };
    default:
      throw new Error("Unknown session event.");
  }
}

export function createHost({ input, output, errors, workerUrl = new URL("./worker.mjs", import.meta.url), settingsWorkerUrl = new URL("./settings-worker.mjs", import.meta.url), workerOptions = {} }) {
  const sessions = new Map();
  let closing = false;
  const send = (sessionId, event) => output.write(JSON.stringify({ sessionId, event }) + "\n");
  const lines = createInterface({ input });
  const finished = new Promise(resolve => {
    const finish = () => {
      if (!closing || sessions.size) return;
      lines.close();
      resolve();
    };
    const dispatch = (entry, event) => {
      const next = transitionSession(entry.state, event);
      entry.state = next.state;
      for (const action of next.actions) {
        switch (action.type) {
          case "write":
            entry.worker.stdin.write(JSON.stringify(action.command) + "\n");
            break;
          case "reject":
            throw new Error("The session is closed.");
          case "send":
            send(entry.sessionId, action.event);
            break;
          case "closeInput":
            entry.worker.stdin.end(JSON.stringify({ type: "close" }) + "\n");
            entry.timeout = setTimeout(() => dispatch(entry, { type: "timeout" }), 5000);
            break;
          case "terminate":
            void entry.worker.terminate();
            break;
          case "release":
            clearTimeout(entry.timeout);
            if (sessions.get(entry.sessionId) === entry) sessions.delete(entry.sessionId);
            break;
          case "finish":
            finish();
            break;
        }
      }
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
          const worker = new Worker(command.settings ? settingsWorkerUrl : workerUrl, {
            ...workerOptions,
            env: { ...process.env, PI_CODING_AGENT_DIR: `/sessions/${sessionId}`, PHONE_OWNER: command.deviceOwner, PHONE_DISPLAY_POLICY: command.displayPolicy },
            stdin: true, stdout: true, stderr: true,
          });
          const entry = { sessionId, worker, state: { phase: "running", fatalReported: false } };
          sessions.set(sessionId, entry);
          createInterface({ input: worker.stdout }).on("line", value => {
            try {
              dispatch(entry, { type: "output", value: JSON.parse(value) });
            } catch {
              dispatch(entry, { type: "invalidOutput" });
            }
          });
          worker.stderr.on("data", data => errors.write(data));
          worker.stdin.on("error", () => {});
          worker.on("error", error => dispatch(entry, { type: "error", message: error.message }));
          worker.on("exit", code => dispatch(entry, { type: "exit", code }));
          worker.stdin.write(JSON.stringify({ type: "initialize", cwd: command.cwd }) + "\n");
        } else if (command.type === "command") {
          const entry = sessions.get(sessionId);
          if (!entry) throw new Error("The session is closed.");
          dispatch(entry, { type: "command", command: command.command });
        } else if (command.type === "close") {
          const entry = sessions.get(sessionId);
          if (entry) dispatch(entry, { type: "close" });
        } else throw new Error("Unknown host command.");
      } catch (error) {
        send(command?.sessionId, { type: "fatal", error: error.message });
        if (command?.type === "open" && typeof command.sessionId === "string" && !sessions.has(command.sessionId)) {
          send(command.sessionId, { type: "closed" });
        }
      }
    });
    lines.on("close", () => {
      closing = true;
      for (const entry of sessions.values()) dispatch(entry, { type: "close" });
      finish();
    });
  });
  return { finished, close: () => lines.close() };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const { prepareWorkspace } = await import("./workspace.mjs");
  await prepareWorkspace("/workspace", new URL("./workspace/AGENTS.md", import.meta.url));
  const host = createHost({ input: process.stdin, output: process.stdout, errors: process.stderr });
  process.on("SIGTERM", host.close);
  process.on("SIGINT", host.close);
  await host.finished;
}
