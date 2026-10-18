import { spawn } from "node:child_process";
import { randomBytes, timingSafeEqual } from "node:crypto";
import { chmod, mkdir, readFile, realpath, writeFile } from "node:fs/promises";
import { createServer } from "node:net";
import { homedir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { createInterface } from "node:readline";
import { fileURLToPath, pathToFileURL } from "node:url";

const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const maxLine = 1024 * 1024;
function safeProject(project) {
  return project === null || (typeof project === "string" && project !== "." && project !== ".." && project.length > 0 && Buffer.byteLength(project) <= 255 && !/[/\\\x00-\x1f\x7f]/.test(project));
}
export async function loadToken(path) {
  await mkdir(dirname(path), { recursive: true, mode: 0o700 });
  try { await writeFile(path, randomBytes(32).toString("hex"), { flag: "wx", mode: 0o600 }); }
  catch (error) { if (error.code !== "EEXIST") throw error; }
  await chmod(path, 0o600);
  const token = (await readFile(path, "utf8")).trim();
  if (!/^[0-9a-f]{64}$/.test(token)) throw new Error("Invalid bridge token file");
  return token;
}

export async function createBridge({ token, dataRoot, source, port = 18766, startupTimeout = 30000, spawnWorker }) {
  if (!/^[0-9a-f]{64}$/.test(token) || !source || !Number.isInteger(port) || port < 0 || port > 65535) throw new Error("Invalid bridge configuration");
  dataRoot = resolve(dataRoot);
  const sessions = new Map();
  const sockets = new Set();
  let closing = false;
  const send = (socket, event) => {
    if (!socket.destroyed) {
      if (socket.writableLength > 8 * maxLine) socket.destroy();
      else socket.write(JSON.stringify(event) + "\n");
    }
  };
  function fail(session) {
    if (session.phase === "failed") return;
    const wasStarting = session.phase === "starting";
    session.phase = "failed";
    session.rejectReady(new Error("Termux Pi worker stopped"));
    clearTimeout(session.timer);
    sessions.delete(session.id);
    for (const socket of session.sockets) {
      if (wasStarting) send(socket, { type: "response", command: "connect", success: false, error: "Termux Pi worker could not start" });
      send(socket, { type: "fatal", error: "Termux Pi worker stopped" });
      socket.end();
    }
    session.child?.kill();
  }
  async function attach(request, socket) {
    let session = sessions.get(request.sessionId);
    if (session) {
      if (session.project !== request.project || session.apiKey !== request.apiKey) throw new Error("Session configuration differs");
      session.sockets.add(socket);
      return session;
    }
    const sessionDir = join(dataRoot, "sessions", request.sessionId);
    await mkdir(sessionDir, { recursive: true, mode: 0o700 });
    const configPath = join(sessionDir, "bridge.json");
    const config = JSON.stringify({ project: request.project });
    try { await writeFile(configPath, config, { flag: "wx", mode: 0o600 }); }
    catch (error) {
      if (error.code !== "EEXIST") throw error;
      if ((await readFile(configPath, "utf8")) !== config) throw new Error("Session project differs");
    }
    const cwd = request.project === null ? join(dataRoot, "workspace") : join(dataRoot, "projects", request.project);
    await mkdir(cwd, { recursive: true });
    if (await realpath(cwd) !== resolve(cwd)) throw new Error("Workspace symlinks are unsupported");
    session = sessions.get(request.sessionId);
    if (session) {
      if (session.project !== request.project || session.apiKey !== request.apiKey) throw new Error("Session configuration differs");
      session.sockets.add(socket);
      return session;
    }
    if (closing) throw new Error("Bridge closing");
    const child = spawnWorker ? spawnWorker({ cwd, sessionDir, request }) : spawn(process.execPath, [
      "--import", join(source, "packages/coding-agent/src/experimental/source-resolver.ts"),
      fileURLToPath(new URL("./worker.mjs", import.meta.url)),
    ], { cwd, stdio: ["pipe", "pipe", "pipe"], env: { ...process.env, PI_DURABLE_SOURCE: source, PI_CODING_AGENT_DIR: sessionDir, DEEPSEEK_API_KEY: request.apiKey } });
    session = { id: request.sessionId, project: request.project, apiKey: request.apiKey, phase: "starting", child, sockets: new Set([socket]), snapshot: null };
    session.ready = new Promise((accept, reject) => { session.resolveReady = accept; session.rejectReady = reject; });
    sessions.set(session.id, session);
    session.timer = setTimeout(() => fail(session), startupTimeout);
    child.on("error", () => fail(session));
    child.on("exit", () => fail(session));
    child.stdin.on("error", () => fail(session));
    child.stderr.resume();
    createInterface({ input: child.stdout }).on("line", line => {
      try {
        const event = JSON.parse(line);
        if (event.type === "ready") {
          session.phase = "ready";
          clearTimeout(session.timer);
          session.resolveReady();
        } else if (event.type === "fatal") fail(session);
        else {
          if (event.type === "snapshot") session.snapshot = event;
          for (const client of session.sockets) send(client, event);
        }
      } catch { fail(session); }
    });
    child.stdin.write(JSON.stringify({ type: "initialize", cwd, sessionId: request.sessionId }) + "\n");
    return session;
  }
  const server = createServer(socket => {
    sockets.add(socket);
    socket.setEncoding("utf8");
    let buffer = "";
    let phase = "unauthenticated";
    let session;
    let queue = Promise.resolve();
    const reject = (request, error, disconnect = false) => {
      send(socket, { id: request?.id, type: "response", command: request?.type ?? "connect", success: false, error });
      if (disconnect) { phase = "closed"; socket.end(); }
    };
    socket.on("error", () => {});
    socket.on("close", () => { sockets.delete(socket); session?.sockets.delete(socket); });
    socket.on("data", chunk => {
      buffer += chunk;
      if (Buffer.byteLength(buffer) > maxLine) { reject(null, "Request too large", true); return; }
      let newline;
      while ((newline = buffer.indexOf("\n")) !== -1) {
        const line = buffer.slice(0, newline);
        buffer = buffer.slice(newline + 1);
        queue = queue.then(async () => {
          if (phase === "closed" || socket.destroyed) return;
          let request;
          try { request = JSON.parse(line); } catch { reject(null, "Invalid JSON", true); return; }
          if (!request || typeof request !== "object") { reject(null, "Invalid request", true); return; }
          if (phase === "unauthenticated") {
            if (request.type !== "connect" || typeof request.token !== "string" || !/^[0-9a-f]{64}$/.test(request.token) || !timingSafeEqual(Buffer.from(request.token), Buffer.from(token))) { reject(request, "Authentication failed", true); return; }
            if (!uuid.test(request.sessionId ?? "") || !safeProject(request.project) || typeof request.apiKey !== "string" || !request.apiKey.trim() || request.apiKey.length > 4096) { reject(request, "Invalid connection configuration", true); return; }
            phase = "connecting";
            try {
              session = await attach(request, socket);
              await session.ready;
              phase = "attached";
              if (socket.destroyed) { session.sockets.delete(socket); return; }
              if (session.phase === "ready") {
                send(socket, { type: "response", command: "connect", success: true });
                if (session.snapshot) send(socket, session.snapshot);
              }
            } catch { reject(request, "Unable to start Termux session", true); }
            return;
          }
          if (session?.phase !== "ready") { reject(request, "Termux session is not ready"); return; }
          if (!((typeof request.id === "string" && request.id.length <= 128) || Number.isSafeInteger(request.id)) || !["get_state", "get_messages", "prompt", "abort"].includes(request.type) || (request.type === "prompt" && (typeof request.message !== "string" || !request.message.trim()))) { reject(request, "Invalid command"); return; }
          session.child.stdin.write(JSON.stringify({ id: request.id, type: request.type, ...(request.type === "prompt" ? { message: request.message } : {}) }) + "\n");
        }).catch(() => reject(null, "Bridge operation failed", true));
      }
    });
  });
  await new Promise((accept, reject) => { server.once("error", reject); server.listen(port, "127.0.0.1", accept); });
  return {
    server,
    async close() {
      closing = true;
      for (const socket of sockets) socket.destroy();
      await new Promise(accept => server.close(accept));
      await Promise.all([...sessions.values()].map(session => new Promise(accept => {
        clearTimeout(session.timer);
        if (session.child.exitCode !== null) { accept(); return; }
        const timer = setTimeout(() => { session.child.kill("SIGKILL"); accept(); }, 5000);
        session.child.once("exit", () => { clearTimeout(timer); accept(); });
        session.child.kill();
      })));
    },
  };
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  try {
    const token = await loadToken(process.env.PI_BRIDGE_TOKEN_FILE ?? join(homedir(), ".config/mybot-bridge/token"));
    const bridge = await createBridge({ token, dataRoot: process.env.PI_BRIDGE_DATA_DIR ?? join(homedir(), "mybot"), source: process.env.PI_DURABLE_SOURCE, port: Number(process.env.PI_BRIDGE_PORT ?? 18766) });
    console.log(`Pi bridge listening on 127.0.0.1:${bridge.server.address().port}`);
    for (const signal of ["SIGTERM", "SIGINT"]) process.once(signal, () => void bridge.close());
  } catch { console.error("Pi bridge could not start. Check its configuration."); process.exitCode = 1; }
}
