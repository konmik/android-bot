import { spawn } from "node:child_process";
import { randomUUID } from "node:crypto";
import { mkdir, rm } from "node:fs/promises";
import { readFileSync } from "node:fs";
import { performance } from "node:perf_hooks";
import { createInterface } from "node:readline";

async function runBenchmark() {
  const configuration = JSON.parse(readFileSync(0, "utf8"));
  const samples = [];
  const verification = [];
  for (let trial = 1; trial <= configuration.runs; trial++) {
    const started = performance.now();
    const child = spawn("/usr/local/bin/node", configuration.arguments, { stdio: ["pipe", "pipe", "pipe"] });
    const events = [];
    const waiting = new Set();
    const sessions = [];
    let failure;
    const exited = new Promise(resolve => child.on("exit", (code, signal) => {
      failure ??= new Error(`Host exited with code ${code} and signal ${signal}.`);
      for (const check of waiting) check();
      resolve();
    }));
    child.on("error", error => {
      failure = error;
      for (const check of waiting) check();
    });
    child.stdin.on("error", error => {
      failure ??= error;
      for (const check of waiting) check();
    });
    child.stderr.resume();
    createInterface({ input: child.stdout }).on("line", line => {
      try {
        const event = JSON.parse(line);
        if (event.event?.type === "fatal") failure = new Error(event.event.error);
        events.push(event);
      } catch (error) {
        failure = error;
      }
      for (const check of waiting) check();
    });
    const until = predicate => new Promise((resolve, reject) => {
      const timeout = setTimeout(() => {
        waiting.delete(check);
        reject(new Error("Startup response timed out."));
      }, 60_000);
      const check = () => {
        const match = events.find(predicate);
        if (!match && !failure) return;
        clearTimeout(timeout);
        waiting.delete(check);
        if (failure) reject(failure);
        else resolve(match.event);
      };
      waiting.add(check);
      check();
    });
    const send = command => child.stdin.write(JSON.stringify(command) + "\n");
    try {
      for (const scenario of ["cold_chat", "warm_chat", "settings"]) {
        const sessionId = randomUUID();
        sessions.push(sessionId);
        await mkdir(`/sessions/${sessionId}`, { recursive: true });
        const start = scenario === "cold_chat" ? started : performance.now();
        const settings = scenario === "settings";
        const command = settings ? "get_catalog" : "get_messages";
        send({ type: "open", sessionId, cwd: "/workspace", deviceOwner: "startup-benchmark", displayPolicy: "VirtualOnly", settings });
        if (!settings) send({ type: "command", sessionId, command: { type: "get_state", id: `${sessionId}-state` } });
        send({ type: "command", sessionId, command: { type: command, id: sessionId } });
        if (!settings) {
          const state = await until(event => event.sessionId === sessionId && event.event.type === "response" && event.event.id === `${sessionId}-state`);
          if (!state.success) throw new Error(state.error ?? "get_state failed.");
        }
        const response = await until(event => event.sessionId === sessionId && event.event.type === "response" && event.event.id === sessionId);
        const elapsedMs = performance.now() - start;
        if (!response.success) throw new Error(response.error ?? `${command} failed.`);
        if (settings) {
          if (!Array.isArray(response.data?.providers)) throw new Error("Missing provider catalog.");
        } else if (!Array.isArray(response.data?.messages) || response.data.messages.length || response.data.isBusy) {
          throw new Error("Expected an empty, idle conversation.");
        } else if (!response.data.model?.provider || !response.data.model.modelId) {
          throw new Error("The conversation has no available model.");
        }
        samples.push({ trial, scenario, elapsedMs, success: true });
        send({ type: "close", sessionId });
        await until(event => event.sessionId === sessionId && event.event.type === "closed");
      }
      if (configuration.verifyChat && trial === 1) {
        const sessionId = randomUUID();
        const marker = `startup-check-${randomUUID()}`;
        const text = message => typeof message.content === "string" ? message.content : (message.content ?? []).filter(block => block.type === "text").map(block => block.text).join("\n");
        sessions.push(sessionId);
        await mkdir(`/sessions/${sessionId}`, { recursive: true });
        const open = () => send({ type: "open", sessionId, cwd: "/workspace", deviceOwner: "startup-benchmark", displayPolicy: "VirtualOnly" });
        open();
        await until(event => event.sessionId === sessionId && event.event.type === "ready");
        const promptId = randomUUID();
        send({ type: "command", sessionId, command: { type: "prompt", id: promptId, message: `Use the bash tool to run printf '${marker}', then reply with exactly ${marker}.` } });
        const accepted = await until(event => event.sessionId === sessionId && event.event.type === "response" && event.event.id === promptId);
        if (!accepted.success) throw new Error(accepted.error ?? "Prompt was not accepted.");
        const completed = await until(event => event.sessionId === sessionId && event.event.type === "snapshot" && !event.event.data?.isBusy && (event.event.error || event.event.data?.messages?.some(message => message.role === "assistant" && text(message).includes(marker))));
        if (completed.error) throw new Error(completed.error);
        if (!completed.data.messages.some(message => message.role === "toolResult" && text(message).includes(marker))) throw new Error("The requested shell tool did not produce its marker.");
        send({ type: "close", sessionId });
        await until(event => event.sessionId === sessionId && event.event.type === "closed");
        events.length = 0;
        open();
        const restoredId = randomUUID();
        send({ type: "command", sessionId, command: { type: "get_messages", id: restoredId } });
        const restored = await until(event => event.sessionId === sessionId && event.event.type === "response" && event.event.id === restoredId);
        if (!restored.success || !restored.data?.messages?.some(message => message.role === "assistant" && text(message).includes(marker))) throw new Error("Conversation history was not restored.");
        const clearId = randomUUID();
        send({ type: "command", sessionId, command: { type: "clear", id: clearId } });
        const cleared = await until(event => event.sessionId === sessionId && event.event.type === "response" && event.event.id === clearId);
        if (!cleared.success) throw new Error(cleared.error ?? "Could not clear the benchmark conversation.");
        const emptyId = randomUUID();
        send({ type: "command", sessionId, command: { type: "get_messages", id: emptyId } });
        const empty = await until(event => event.sessionId === sessionId && event.event.type === "response" && event.event.id === emptyId);
        if (!empty.success || empty.data?.messages?.length !== 0) throw new Error("Cleared conversation still has messages.");
        send({ type: "close", sessionId });
        await until(event => event.sessionId === sessionId && event.event.type === "closed");
        verification.push({ prompt: true, shellTool: true, restoredHistory: true, clear: true });
      }
    } catch (error) {
      samples.push({ trial, success: false, error: error.message });
      process.exitCode = 1;
    } finally {
      child.stdin.end();
      const deadline = setTimeout(() => child.kill("SIGKILL"), 10_000);
      await exited;
      clearTimeout(deadline);
      for (const sessionId of sessions) await rm(`/sessions/${sessionId}`, { recursive: true, force: true });
    }
    if (process.exitCode) break;
  }
  process.stdout.write(JSON.stringify({ samples, verification, failures: samples.filter(sample => !sample.success).length }) + "\n");
}

await runBenchmark();
