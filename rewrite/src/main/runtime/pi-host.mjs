import {
  VERSION,
  createAgentSessionFromServices,
  createAgentSessionRuntime,
  createAgentSessionServices,
  getAgentDir,
  runRpcMode,
  SessionManager,
  SettingsManager,
} from "@earendil-works/pi-coding-agent";

const cwd = process.cwd();
const settingsManager = SettingsManager.inMemory();
const runtime = await createAgentSessionRuntime(async target => {
  const services = await createAgentSessionServices({
    cwd: target.cwd,
    agentDir: target.agentDir,
    settingsManager,
    resourceLoaderOptions: { noExtensions: true },
  });
  const session = await createAgentSessionFromServices({
    services,
    sessionManager: target.sessionManager,
    sessionStartEvent: target.sessionStartEvent,
  });
  return { ...session, services, diagnostics: services.diagnostics };
}, {
  cwd,
  agentDir: getAgentDir(),
  sessionManager: SessionManager.inMemory(cwd),
});

process.stdout.write(JSON.stringify({ version: VERSION }) + "\n");
await runRpcMode(runtime);
