import assert from "node:assert/strict";
import { test } from "node:test";
import { mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { SessionImages } from "../../scripts/runtime/environment/images.mjs";
import { snapshot } from "../../scripts/runtime/environment/snapshot.mjs";

const bytes = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVQIHWP4z8DwHwAFgAI/ScLbtAAAAABJRU5ErkJggg==", "base64");
const guest = "/sessions/chat-1";

function setup(t) {
  const directory = mkdtempSync(join(tmpdir(), "com.zoffl.android.bot-images-"));
  t.after(() => rmSync(directory, { recursive: true, force: true }));
  return { directory, images: new SessionImages(directory, guest) };
}

test("prompt reads final file bytes and snapshots retain that same file across restart", t => {
  const { directory, images } = setup(t);
  writeFileSync(join(directory, "attachments", "picked.png"), bytes);
  const image = { path: `${guest}/attachments/picked.png`, mimeType: "image/png" };
  const content = images.prompt("Describe this", [image]);
  assert.deepEqual(content, [{ type: "text", text: "Describe this" }, { type: "image", data: bytes.toString("base64"), mimeType: "image/png" }]);
  const message = { role: "user", content };
  assert.deepEqual(images.messages([message])[0].content, [{ type: "text", text: "Describe this" }, { type: "image", ...image }]);
  const restored = new SessionImages(directory, guest);
  assert.deepEqual(restored.messages([message]), images.messages([message]));
  assert.deepEqual(readdirSync(join(directory, "attachments")), ["picked.png"]);
  assert.deepEqual(readFileSync(join(directory, "attachments", "picked.png")), bytes);
});

test("image only prompts work and ordinary text remains a string", t => {
  const { directory, images } = setup(t);
  writeFileSync(join(directory, "attachments", "picked.png"), bytes);
  assert.equal(images.prompt("hello"), "hello");
  const content = images.prompt("", [{ path: `${guest}/attachments/picked.png`, mimeType: "image/png" }]);
  assert.equal(content.length, 1);
  assert.equal(content[0].type, "image");
});

test("older images are persisted once and remain referenced through history and live updates", t => {
  const { directory, images } = setup(t);
  const image = { type: "image", data: bytes.toString("base64"), mimeType: "image/png" };
  const view = { conversation: { docs: {}, entries: Array.from({ length: 80 }, (_, id) => ({ id, model: [{ role: "user", content: [image] }] })) } };
  const recent = snapshot(view, { activity: "idle", message: "" });
  const first = images.messages(recent.data.messages);
  const expanded = snapshot(view, { activity: "idle", message: "" }, 0, { start: recent.data.historyCursor, before: recent.data.historyCursor });
  const all = images.messages(expanded.data.messages);
  assert.deepEqual(all.slice(-first.length), first);
  assert.equal(all[0].content[0].data, undefined);
  assert.equal(all[0].content[0].path, first[0].content[0].path);
  const restored = new SessionImages(directory, guest);
  assert.deepEqual(restored.messages(expanded.data.messages), all);
  assert.equal(readdirSync(join(directory, "attachments")).length, 1);
});

test("invalid paths and missing files fail without preventing the next prompt", t => {
  const { directory, images } = setup(t);
  writeFileSync(join(directory, "attachments", "picked.png"), bytes);
  for (const path of ["/credentials/auth.json", "/sessions/other/attachments/picked.png", `${guest}/attachments/../auth.json`, `${guest}/attachments/missing.png`, "picked.png"]) {
    assert.throws(() => images.prompt("read", [{ path, mimeType: "image/png" }]));
  }
  assert.throws(() => images.prompt("read", [{ path: `${guest}/attachments/picked.png`, mimeType: "text/plain" }]));
  assert.equal(images.prompt("Continue"), "Continue");
  assert.equal(images.prompt("read", [{ path: `${guest}/attachments/picked.png`, mimeType: "image/png" }])[1].data, bytes.toString("base64"));
  assert.deepEqual(readFileSync(join(directory, "attachments", "picked.png")), bytes);
});
