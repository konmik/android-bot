import { readFile } from "node:fs/promises";

const pngSignature = Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]);
const screenshotPathPattern = /^\/device-control\/screenshots\/[a-zA-Z0-9-]+\.png$/;

function parseJsonOutput(text) {
  try { return JSON.parse(text); } catch {}
  const last = text.slice(text.lastIndexOf("\n") + 1).trim();
  if (!last || last === text) return null;
  try { return JSON.parse(last); } catch { return null; }
}

function findScreenshot(parsed) {
  if (typeof parsed.result?.path === "string") return parsed.result;
  if (Array.isArray(parsed.result?.results)) {
    return parsed.result.results.findLast(entry => entry?.command === "screenshot")?.result;
  }
  return undefined;
}

function hasValidMetadata(image) {
  return typeof image?.path === "string" &&
    screenshotPathPattern.test(image.path) &&
    Number.isSafeInteger(image.width) && image.width > 0 &&
    Number.isSafeInteger(image.height) && image.height > 0;
}

function matchesPng(bytes, image) {
  return bytes.length >= 24 &&
    bytes.subarray(0, 8).equals(pngSignature) &&
    bytes.readUInt32BE(16) === image.width &&
    bytes.readUInt32BE(20) === image.height;
}

export function createScreenshotAttachmentExtension({ defineExtension, hook, ToolTask, readScreenshot = readFile }) {
  async function afterTool(call, result, _api, context) {
    if (call?.name !== "bash" || result?.isError || !Array.isArray(result?.output)) return result;
    const text = result.output.filter(b => b?.type === "text" && typeof b.text === "string").map(b => b.text).join("\n").trim();
    const parsed = text ? parseJsonOutput(text) : null;
    if (parsed?.ok !== true) return result;
    const image = findScreenshot(parsed);
    if (!hasValidMetadata(image)) return result;
    const signal = context?.abortSignal;
    signal?.throwIfAborted();
    let raw;
    try { raw = await readScreenshot(image.path, { signal }); } catch (error) {
      if (signal?.aborted || error?.name === "AbortError") throw error;
      return result;
    }
    signal?.throwIfAborted();
    if (!raw) return result;
    const bytes = Buffer.isBuffer(raw) ? raw : Buffer.from(raw);
    if (!matchesPng(bytes, image)) return result;
    return { ...result, output: [...result.output, { type: "image", data: bytes.toString("base64"), mimeType: "image/png" }] };
  }

  return defineExtension({ name: "device-screenshots", hooks: [hook(ToolTask, { afterTool })] });
}
