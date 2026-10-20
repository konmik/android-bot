#!/usr/bin/env bash
exec node --input-type=module - "$@" <<'NODE'
const fail = message => {
  console.error(message);
  process.exit(1);
};
const args = process.argv.slice(2);
if (args.length !== 1 || !args[0].trim() || [...args[0]].length > 128) {
  fail('Usage: bash search.sh "query" (1-128 characters).');
}
import { readFileSync } from "node:fs";
import { join } from "node:path";
let key = process.env.DEEPSEEK_API_KEY;
if (process.env.PI_CODING_AGENT_DIR) {
  let auth;
  try {
    auth = JSON.parse(readFileSync(join(process.env.PI_CODING_AGENT_DIR, "auth.json"), "utf8"));
  } catch (error) {
    if (error.code !== "ENOENT") fail("Could not read saved API credentials.");
  }
  if (auth !== undefined) {
    if (!auth || typeof auth !== "object" || Array.isArray(auth)) fail("Invalid saved API credentials.");
    if (Object.hasOwn(auth, "deepseek")) {
      const credential = auth.deepseek;
      if (!credential || credential.type !== "api_key" || typeof credential.key !== "string" ||
          !credential.key || /[\s\p{Cc}$]/u.test(credential.key) || credential.key.startsWith("!")) {
        fail("Invalid saved DeepSeek API key.");
      }
      key = credential.key;
    }
  }
}
if (!key?.trim()) fail("DEEPSEEK_API_KEY is required.");
try {
  const response = await fetch("https://api.deepseek.com/v1/tools/search", {
    method: "POST",
    headers: { Authorization: `Bearer ${key}`, "Content-Type": "application/json" },
    body: JSON.stringify({ query: args[0], count: 5 }),
    signal: AbortSignal.timeout(30000),
    redirect: "error",
  });
  if (!response.ok) fail(`Web search failed (HTTP ${response.status}).`);
  const data = await response.json();
  if (!Array.isArray(data.results)) fail("Web search returned invalid results.");
  const results = data.results.slice(0, 5).map(result => {
    if (!result || typeof result.title !== "string" || typeof result.url !== "string" || typeof result.summary !== "string") {
      fail("Web search returned invalid results.");
    }
    return { title: result.title, url: result.url, summary: result.summary.slice(0, 800) };
  });
  console.log(JSON.stringify(results));
} catch {
  fail("Web search failed. Check the network and try again.");
}
NODE
