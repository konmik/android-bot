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
const key = process.env.DEEPSEEK_API_KEY;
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
