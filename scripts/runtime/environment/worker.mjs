import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { readdir, symlink, lstat, rename, readlink } from "node:fs/promises";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { createInterface } from "node:readline";
import { MessageIdentities, snapshot } from "./snapshot.mjs";
import { SessionImages } from "./images.mjs";
import { createPhoneExtension } from "./phone.mjs";

const output = process.stdout.write.bind(process.stdout);
console.log = console.info = console.warn = console.error = () => {};
const secret = process.env.DEEPSEEK_API_KEY;
function send(event) {
  const secrets = [secret];
  try { secrets.push(JSON.parse(readFileSync("/credentials/auth.json", "utf8")).deepseek?.key); } catch {}
  const line = JSON.stringify(event, (_key, value) => typeof value === "string" ? secrets.filter(Boolean).reduce((text, key) => text.replaceAll(key, "[redacted]"), value) : value);
  output(line + "\n");
}
let durable;
let images;
let lastNotice = 0;
let lastError;
let closing = false;
let historyStart;
const identities = new MessageIdentities();
function currentSnapshot(before) {
  const view = durable.view.current();
  const event = snapshot(view, Date.now(), { start: historyStart, before, identities });
  event.data.isBusy = event.data.isStreaming || (view.conversation.docs["pi.live"]?.compactions?.length ?? 0) > 0 || Object.keys(view.tasks?.tasks ?? {}).length > 0;
  event.data.messages = images.messages(event.data.messages);
  historyStart = event.data.historyCursor;
  return event;
}
function publish() {
  const view = durable.view.current();
  const event = currentSnapshot();
  const notices = view.notices.filter(notice => notice.id > lastNotice);
  lastNotice = Math.max(lastNotice, ...view.notices.map(notice => notice.id));
  const error = notices.findLast(notice => notice.level === "error");
  if (error) lastError = error.message;
  if (lastError) event.error = lastError;
  send(event);
}
async function close() {
  if (closing) return;
  closing = true;
  await queue;
  await durable?.close();
  process.exit(0);
}
process.on("SIGTERM", () => void close());
process.on("SIGINT", () => void close());
const input = createInterface({ input: process.stdin });
input.on("close", () => void close());
let queue = Promise.resolve();
input.on("line", line => {
  if (closing) return;
  if (JSON.parse(line).type === "close") {
    void close();
    return;
  }
  queue = queue.then(async () => {
    const command = JSON.parse(line);
    if (command.type === "initialize") {
      images = new SessionImages(process.env.PI_CODING_AGENT_DIR);
      const auth = join(process.env.PI_CODING_AGENT_DIR, "auth.json");
      let current;
      try { current = await lstat(auth); } catch (error) { if (error.code !== "ENOENT") throw error; }
      if (current && (!current.isSymbolicLink() || await readlink(auth) !== "/credentials/auth.json")) {
        await rename(auth, join(process.env.PI_CODING_AGENT_DIR, "auth.json.previous"));
        current = undefined;
      }
      if (!current) await symlink("/credentials/auth.json", auth);
      const { SettingsManager } = await import(pathToFileURL(join(process.env.PI_DURABLE_SOURCE, "packages/coding-agent/src/core/settings-manager.ts")));
      const settings = SettingsManager.create(command.cwd);
      settings.setSkillPaths([...new Set([...settings.getSkillPaths(), "/opt/mybot/.agents/skills"])]);
      await settings.flush();
      const root = join(process.env.PI_CODING_AGENT_DIR, "experimental", "durable-sessions", createHash("sha256").update(command.cwd).digest("hex").slice(0, 24));
      let existing = [];
      try { existing = await readdir(root); } catch (error) { if (error.code !== "ENOENT") throw error; }
      const { openDurable } = await import(pathToFileURL(join(process.env.PI_DURABLE_SOURCE, "packages/coding-agent/src/experimental/durable/runtime.ts")));
      const { Type } = await import(pathToFileURL(join(process.env.PI_DURABLE_SOURCE, "packages/ai/src/index.ts")));
      const phoneApi = await import(pathToFileURL(join(process.env.PI_DURABLE_SOURCE, "packages/durable/src/index.ts")));
      const { request } = await import("./.agents/skills/device-control/scripts/phone.mjs");
      const phone = createPhoneExtension({ Type, ...phoneApi, request });
      const continuing = existing.some(name => /^\d{13}-[0-9a-f-]{36}$/.test(name));
      durable = await openDurable({ cwd: command.cwd, continueSession: continuing, extensions: [phone] });
      if (!continuing || !durable.view.current().conversation.docs["pi.agent"]?.model) {
        await durable.controller.setModel({ provider: "deepseek", modelId: "deepseek-flash" });
      }
      durable.view.subscribe(publish);
      send({ type: "ready" });
      publish();
      return;
    }
    const respond = data => send({ id: command.id, type: "response", command: command.type, success: true, data });
    if (!durable) throw new Error("Not ready");
    if (command.type === "get_state" || command.type === "get_messages") {
      respond(currentSnapshot().data);
    } else if (command.type === "load_history") {
      respond(currentSnapshot(command.before).data);
    } else if (command.type === "prompt") {
      lastError = undefined;
      try {
        if (command.images?.length) {
          const selected = durable.view.current().conversation.docs["pi.agent"]?.model;
          if (selected && /^[a-z0-9_-]+$/i.test(selected.provider)) {
            const catalog = JSON.parse(readFileSync(join(process.env.PI_DURABLE_SOURCE, "packages/ai/src/providers/data", `${selected.provider}.json`), "utf8"));
            const model = Object.values(catalog).flatMap(group => Object.values(group)).find(model => model.id === selected.modelId);
            if (!model?.input?.includes("image")) {
              if (selected.provider === "deepseek") await durable.controller.setModel({ provider: "deepseek", modelId: "deepseek-flash" });
              else throw new Error("The selected model does not support images.");
            }
          }
        }
        await durable.controller.submit(images.prompt(command.message, command.images), "followUp");
      } catch (error) {
        send({ id: command.id, type: "response", command: "prompt", success: false, error: error.message });
        return;
      }
      respond({ disposition: "accepted", isStreaming: true });
      publish();
    } else if (command.type === "abort") {
      await durable.controller.abort();
      respond({});
      publish();
    }
  }).catch(error => {
    send({ type: "fatal", error: "Pi worker operation failed. " + error.message });
    void close();
  });
});
