import { createInterface } from "node:readline";
import { ModelRuntime, readStoredCredential, SettingsManager } from "@earendil-works/pi-coding-agent";
import { getSupportedThinkingLevels, clampThinkingLevel } from "@earendil-works/pi-ai";
import { Type } from "typebox";
import { defineExtension, defineTool, hook, GenerationTask } from "@earendil-works/pi-durable";
import { request } from "./.agents/skills/device-control/scripts/phone.mjs";
import { createPromptSections } from "./extensions/prompt-sections/index.mjs";
import { SessionImages } from "./images.mjs";
import { ConversationCommands } from "./session.mjs";
import { openConversation } from "./durable.mjs";
import { createPhoneExtension } from "./phone.mjs";
import { createModelRuntime } from "./models.mjs";
import { redact } from "./redact.mjs";

function runWorker() {
  const thinking = { getSupportedThinkingLevels, clampThinkingLevel };
  const displayPolicy = process.env.PHONE_DISPLAY_POLICY;
  const output = process.stdout.write.bind(process.stdout);
  console.log = console.info = console.warn = console.error = () => {};
  let encode = redact;
  function send(event, serialize = encode) {
    output(serialize(event) + "\n");
  }
  let durable;
  let commands;
  let closing = false;
  let queue = Promise.resolve();
  async function close() {
    if (closing) return;
    closing = true;
    await queue;
    await commands?.close();
    await durable?.close();
    process.exit(0);
  }
  process.on("SIGTERM", () => void close());
  process.on("SIGINT", () => void close());
  const input = createInterface({ input: process.stdin });
  input.on("close", () => void close());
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
        const settings = SettingsManager.create(command.cwd, "/credentials");
        settings.setSkillPaths([...new Set([...settings.getSkillPaths(), "/opt/mybot/.agents/skills"])]);
        await settings.flush();
        const modelRuntime = await createModelRuntime({ ModelRuntime, readStoredCredential });
        encode = modelRuntime.serializeEvent;
        durable = await openConversation({ cwd: command.cwd, settings, modelRuntime, thinking, extensions: [
          createPhoneExtension({ Type, defineExtension, defineTool, hook, GenerationTask, request, displayPolicy }), await createPromptSections(),
        ] });
        commands = new ConversationCommands(durable, new SessionImages(process.env.PI_CODING_AGENT_DIR), modelRuntime, send, error => {
          send({ type: "fatal", error: "Could not observe the submitted input. " + error.message });
          void close();
        }, thinking);
        durable.view.start(async call => {
          if (closing || call.kind !== "value") return;
          try { await commands.publish(); }
          catch (error) {
            if (closing) return;
            send({ type: "fatal", error: "Could not publish the session. " + error.message });
            void close();
          }
        });
        void durable.closed.then(result => {
          if (result.kind !== "failed" || closing) return;
          send({ type: "fatal", error: "The session storage failed. " + result.error.message });
          void close();
        });
        durable.resume();
        send({ type: "ready" });
        await commands.publish();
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

runWorker();
