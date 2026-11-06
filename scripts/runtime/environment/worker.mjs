import { createInterface } from "node:readline";
import { SessionImages } from "./images.mjs";
import { ConversationCommands } from "./session.mjs";
import { openConversation } from "./durable.mjs";
import { createPhoneExtension } from "./phone.mjs";
import { createModelRuntime, redact, settingsWorker } from "./models.mjs";

const displayPolicy = process.env.PHONE_DISPLAY_POLICY;
const output = process.stdout.write.bind(process.stdout);
console.log = console.info = console.warn = console.error = () => {};
function send(event, serialize = redact) {
  output(serialize(event) + "\n");
}
let durable;
let commands;
let unsubscribe;
let closing = false;
let queue = Promise.resolve();
async function close() {
  if (closing) return;
  closing = true;
  await queue;
  commands?.close();
  unsubscribe?.();
  await durable?.close();
  process.exit(0);
}
process.on("SIGTERM", () => void close());
process.on("SIGINT", () => void close());
const input = createInterface({ input: process.stdin });
if (process.env.MYBOT_SETTINGS === "1") input.pause();
input.on("close", () => void close());
if (process.env.MYBOT_SETTINGS === "1") {
  await settingsWorker(input, send);
} else {
  input.on("line", line => {
    if (closing) return;
    if (JSON.parse(line).type === "close") {
      void close();
      return;
    }
    queue = queue.then(async () => {
      const command = JSON.parse(line);
      if (command.type === "initialize") {
        if (durable) throw new Error("The session is already initialized.");
        const { SettingsManager } = await import("@earendil-works/pi-coding-agent");
        const { Type } = await import("@earendil-works/pi-ai");
        const phoneApi = await import("@earendil-works/pi-durable");
        const { request } = await import("./.agents/skills/device-control/scripts/phone.mjs");
        const { createPromptSections } = await import("./extensions/prompt-sections/index.mjs");
        const settings = SettingsManager.create(command.cwd, "/credentials");
        settings.setSkillPaths([...new Set([...settings.getSkillPaths(), "/opt/mybot/.agents/skills"])]);
        await settings.flush();
        const modelRuntime = await createModelRuntime();
        durable = await openConversation({ cwd: command.cwd, settings, modelRuntime, extensions: [
          createPhoneExtension({ Type, ...phoneApi, request, displayPolicy }), await createPromptSections(),
        ] });
        commands = new ConversationCommands(durable, new SessionImages(process.env.PI_CODING_AGENT_DIR), modelRuntime, send, error => {
          send({ type: "fatal", error: "Could not observe the submitted input. " + error.message });
          void close();
        });
        unsubscribe = durable.view.subscribe(() => {
          try { commands.publish(); }
          catch (error) {
            send({ type: "fatal", error: "Could not publish the session. " + error.message });
            void close();
          }
        });
        void durable.closed.then(({ failure }) => {
          if (!failure || closing) return;
          send({ type: "fatal", error: "The session storage failed. " + failure.message });
          void close();
        });
        durable.resume();
        send({ type: "ready" });
        commands.publish();
      } else {
        if (!commands) throw new Error("Not ready");
        await commands.command(command);
      }
    }).catch(error => {
      send({ type: "fatal", error: "Runtime worker operation failed. " + error.message });
      void close();
    });
  });
}
