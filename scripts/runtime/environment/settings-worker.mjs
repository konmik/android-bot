import { createInterface } from "node:readline";
import { flushCompileCache } from "node:module";
import { ModelRuntime, readStoredCredential, SettingsManager, resolveModelScopeWithDiagnostics } from "@earendil-works/pi-coding-agent";
import { getSupportedThinkingLevels, clampThinkingLevel } from "@earendil-works/pi-ai";
import { settingsWorker } from "./settings.mjs";
import { redact } from "./redact.mjs";

async function runSettingsWorker() {
  const output = process.stdout.write.bind(process.stdout);
  console.log = console.info = console.warn = console.error = () => {};
  const input = createInterface({ input: process.stdin });
  input.pause();
  input.on("close", () => process.exit(0));
  process.on("SIGTERM", () => process.exit(0));
  process.on("SIGINT", () => process.exit(0));
  let flushed = false;
  await settingsWorker(input, (event, serialize = redact) => {
    if (!flushed && event.type === "response" && event.success) {
      flushCompileCache();
      flushed = true;
    }
    output(serialize(event) + "\n");
  }, {
    ModelRuntime, readStoredCredential, SettingsManager, resolveModelScopeWithDiagnostics,
    thinking: { getSupportedThinkingLevels, clampThinkingLevel },
  });
}

await runSettingsWorker();
