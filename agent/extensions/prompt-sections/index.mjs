import { readFile } from "node:fs/promises";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { defineExtension, section, wrapSection } from "@earendil-works/pi-durable";

const sectionKeys = ["preamble", "tools", "rules", "docs", "project_context", "skills", "cwd"];

export async function createPromptSections(directory = new URL("./sections/", import.meta.url)) {
  const path = directory instanceof URL ? fileURLToPath(directory) : directory;
  const wraps = await Promise.all(sectionKeys.map(async key => {
    let content;
    try {
      content = await readFile(join(path, `${key}.md`), "utf8");
    } catch (error) {
      if (error.code === "ENOENT") return;
      throw error;
    }
    return wrapSection(key, () => section(key, () => content, { tag: key !== "preamble" }));
  }));
  return defineExtension({ name: "com.zoffl.android.bot-prompt-sections", wraps: wraps.filter(Boolean) });
}
