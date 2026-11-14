import { readFile } from "node:fs/promises";

function projectPhoneMetadata(value) {
  if (!value || typeof value !== "object" || Array.isArray(value)) return value;
  const { id, screenshotId, path, owner, requestId, sessionId, conversationId, inputOwner, inputLease, inputDeadline,
    generation, targetGeneration, connectionGeneration, ...result } = value;
  return result;
}

function projectPhoneResults(value) {
  const result = projectPhoneMetadata(value);
  if (!Array.isArray(result?.results)) return result;
  return { ...result, results: result.results.map(action => {
    const projected = projectPhoneMetadata(action);
    if (action.args) projected.args = projectPhoneMetadata(action.args);
    if (action.result) {
      projected.result = projectPhoneMetadata(action.result);
      if (action.result.screen) projected.result.screen = projectPhoneMetadata(action.result.screen);
    }
    return projected;
  }) };
}

function projectPhoneMessages(messages) {
  return messages.map(message => {
    if (message.role !== "toolResult" || message.toolName !== "phone" || !Array.isArray(message.content)) return message;
    return { ...message, content: message.content.map(block => {
      if (block.type !== "text") return block;
      let result;
      try { result = JSON.parse(block.text); } catch { return block; }
      return { ...block, text: JSON.stringify(projectPhoneResults(result)) };
    }) };
  });
}

export function prunePhoneScreenshots(messages) {
  let newest;
  for (let index = messages.length - 1; index >= 0; index--) {
    const message = messages[index];
    if (message.role === "toolResult" && message.toolName === "phone" && message.content?.some(block => block.type === "image")) {
      newest = index;
      break;
    }
  }
  return messages.map((message, index) => {
    if (index === newest || message.role !== "toolResult" || message.toolName !== "phone" || !Array.isArray(message.content)) return message;
    return { ...message, content: message.content.filter(block => block.type !== "image") };
  });
}

export function createPhoneExtension({ Type, defineExtension, defineTool, hook, GenerationTask, request, displayPolicy, readScreenshot = readFile }) {
  if (!["PhysicalAllowed", "VirtualOnly"].includes(displayPolicy)) throw new Error("Invalid display policy.");
  const virtualOnly = displayPolicy === "VirtualOnly";
  const screenshots = new Map();
  const coordinateCommands = new Set(["tap", "long-press", "swipe"]);
  const coordinate = () => Type.Number({ minimum: 0, maximum: 100000 });
  const duration = () => Type.Optional(Type.Integer({ minimum: 1, maximum: 5000 }));
  const action = (command, properties = {}) => Type.Object({
    command: Type.Literal(command),
    ...properties,
    timeoutMs: Type.Optional(Type.Integer({ minimum: 1, maximum: 120000 })),
  }, { additionalProperties: false });
  const actions = Type.Union([
    action("tap", { x: coordinate(), y: coordinate() }),
    action("long-press", { x: coordinate(), y: coordinate(), durationMs: duration() }),
    action("swipe", { x1: coordinate(), y1: coordinate(), x2: coordinate(), y2: coordinate(), durationMs: duration() }),
    action("type", { value: Type.String() }),
    action("editor-action"),
    action("press", { action: Type.Union((virtualOnly ? ["back"] : ["back", "home", "recents", "notifications", "quick-settings"]).map(value => Type.Literal(value))) }),
    action("intent", {
      uri: Type.Optional(Type.String()), action: Type.Optional(Type.String()), data: Type.Optional(Type.String()),
      package: Type.Optional(Type.String()), component: Type.Optional(Type.String()), type: Type.Optional(Type.String()),
      categories: Type.Optional(Type.Array(Type.String())),
      extras: Type.Optional(Type.Record(Type.String(), Type.Union([Type.String(), Type.Number(), Type.Boolean()]))),
      ...(virtualOnly ? {} : { hidden: Type.Optional(Type.Boolean()) }),
    }),
    action("wait", { quietMs: Type.Optional(Type.Integer({ minimum: 50, maximum: 10000 })) }),
  ]);
  return defineExtension({
    name: "phone",
    tools: [defineTool({
      name: "phone",
      description: (virtualOnly ? "This conversation controls apps only on a virtual display. Launch an app with an intent before taking screenshots or using input. Physical screen unlock and global navigation are unavailable. " : "") + "Look up installed apps with apps using an optional name or package query. An empty apps object lists all installed apps. Lookup returns names, packages, and launcher components without screen control. Use apps separately from control options. Control the phone using the coordinates in the latest phone screenshot. Run predictable actions sequentially, then receive a PNG screenshot directly. Capture a fresh screenshot before choosing coordinates after a restart or display change. Accessibility queries and selectors are disabled.",
      parameters: Type.Object({
        apps: Type.Optional(Type.Object({ query: Type.Optional(Type.String()) }, { additionalProperties: false })),
        actions: Type.Optional(Type.Array(actions, { maxItems: 20 })),
        screenshot: Type.Optional(Type.Boolean({ default: true })),
        waitForIdle: Type.Optional(Type.Boolean({ default: true })),
      }, { additionalProperties: false }),
      replay: "unsafe",
      executionMode: "sequential",
      execute: async (input, api, context) => {
        const signal = context.abortSignal;
        if (Object.hasOwn(input, "apps")) {
          const args = input.apps;
          if (Object.keys(input).length !== 1 || !args || typeof args !== "object" || Array.isArray(args) ||
              Object.keys(args).some(key => key !== "query") || Object.hasOwn(args, "query") && typeof args.query !== "string") {
            throw new Error("apps requires an object with an optional query string and cannot be combined with control options.");
          }
          signal?.throwIfAborted();
          const response = await request({ command: "apps", args, timeoutMs: 10000 }, { signal });
          signal?.throwIfAborted();
          if (!response.ok) throw Object.assign(new Error(response.error.message), { code: response.error.code });
          return { output: [{ type: "text", text: JSON.stringify(response.result) }] };
        }
        const screenshotId = screenshots.get(api.conversationId);
        const commands = input.actions ?? [];
        if (virtualOnly && commands.some(command => command.hidden === false || command.command === "press" && command.action !== "back")) {
          throw Object.assign(new Error("This conversation can only control an app on a virtual display."), { code: "policy_denied" });
        }
        if (commands.some(command => coordinateCommands.has(command.command)) && !screenshotId) {
          throw new Error("Capture a phone screenshot before using image coordinates.");
        }
        const batch = commands.map(({ command, timeoutMs, ...args }) => {
          if (coordinateCommands.has(command)) args.screenshotId = screenshotId;
          if (command === "wait") args.idle = true;
          return { command, args, timeoutMs: timeoutMs ?? (command === "wait" ? 30000 : command === "intent" && (virtualOnly || args.hidden) ? 45000 : 10000) };
        });
        if (input.screenshot !== false) {
          if (commands.length && input.waitForIdle !== false && commands.at(-1).command !== "wait") {
            batch.push({ command: "wait", args: { idle: true, quietMs: 300 }, timeoutMs: 10000 });
          }
          batch.push({ command: "screenshot", args: {}, timeoutMs: 10000 });
        }
        const timeoutMs = batch.reduce((total, action) => total + action.timeoutMs, 0);
        if (!batch.length || timeoutMs > 120000) throw new Error("Phone actions must fit within a 120000 ms batch.");
        signal?.throwIfAborted();
        const response = await request({ command: "batch", args: { actions: batch }, timeoutMs }, { signal });
        signal?.throwIfAborted();
        if (!response.ok) throw Object.assign(new Error(response.error.message), { code: response.error.code });
        const results = response.result.results;
        const content = [];
        if (input.screenshot !== false) {
          const image = results.at(-1)?.result;
          if (typeof image?.path !== "string" || !/^\/device-control\/screenshots\/[a-zA-Z0-9-]+\.png$/.test(image.path) || typeof image.screenshotId !== "string" || !image.screenshotId) {
            throw new Error("Invalid phone screenshot response.");
          }
          const bytes = await readScreenshot(image.path, { signal });
          signal?.throwIfAborted();
          if (bytes.length < 24 || !bytes.subarray(0, 8).equals(Buffer.from([137, 80, 78, 71, 13, 10, 26, 10])) || bytes.readUInt32BE(16) !== image.width || bytes.readUInt32BE(20) !== image.height) {
            throw new Error("Phone screenshot dimensions do not match its PNG.");
          }
          content.push({ type: "text", text: JSON.stringify({ results }) });
          content.push({ type: "image", data: bytes.toString("base64"), mimeType: "image/png" });
          screenshots.set(api.conversationId, image.screenshotId);
        } else {
          if (commands.some(command => command.command === "intent")) screenshots.delete(api.conversationId);
          content.push({ type: "text", text: JSON.stringify({ results }) });
        }
        return { output: content };
      },
    })],
    hooks: [hook(GenerationTask, {
      beforeRequest: ({ messages }, api) => {
        screenshots.delete(api.conversationId);
        const latest = messages.findLast(message => message.role === "toolResult" && message.toolName === "phone" &&
          message.content?.some(block => block.type === "image"));
        if (latest) {
          const text = latest.content.find(block => block.type === "text")?.text;
          let result;
          try { result = JSON.parse(text); } catch {}
          const image = result?.results?.findLast(action => action.command === "screenshot")?.result;
          if (typeof image?.screenshotId === "string" && image.screenshotId) {
            screenshots.set(api.conversationId, image.screenshotId);
          }
        }
        return { messages: projectPhoneMessages(prunePhoneScreenshots(messages)) };
      },
    })],
  });
}
