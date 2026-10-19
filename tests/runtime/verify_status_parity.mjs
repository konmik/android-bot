import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";

const root = new URL("../../", import.meta.url);
const upstream = new URL("androidApp/build/generated/runtime/source/upstream/packages/", root);
const { parseColor, colorToHex } = await import(new URL("tui/src/colors.ts", upstream));
const presentation = await readFile(new URL("shared/src/commonMain/kotlin/com/zoffl/mybot/ui/chat/PiStatus.kt", root), "utf8");
const loader = await readFile(new URL("tui/src/components/loader.ts", upstream), "utf8");
const frames = JSON.parse(loader.match(/const DEFAULT_FRAMES = (\[[^;]+\]);/)[1]).join("");
assert.equal(presentation.match(/SpinnerFrames = "([^"]+)"/)[1], frames);
assert.ok(presentation.includes(`delay(${loader.match(/DEFAULT_INTERVAL_MS = (\d+)/)[1]})`));
const levels = ["Off", "Minimal", "Low", "Medium", "High", "Xhigh", "Max"];
for (const appearance of ["dark", "light"]) {
  const theme = JSON.parse(await readFile(new URL(`coding-agent/src/modes/interactive/theme/${appearance}.json`, upstream), "utf8"));
  const resolve = (value) => theme.vars[value] ? resolve(theme.vars[value]) : value;
  for (const key of [...levels.map((level) => `thinking${level}`), "warning", "muted", "accent"]) {
    const hex = colorToHex(parseColor(resolve(theme.colors[key]))).slice(1).toUpperCase();
    assert.ok(presentation.includes(`0xFF${hex}`), `${appearance} ${key} must match native Pi ${hex}`);
  }
}
console.log("PASS. Spinner frames, interval, and light and dark status colors match the pinned Pi client.");
