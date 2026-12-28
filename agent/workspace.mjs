import { constants } from "node:fs";
import { copyFile, mkdir } from "node:fs/promises";
import { join } from "node:path";

export async function prepareWorkspace(directory, instructions) {
  await mkdir(directory, { recursive: true });
  try {
    await copyFile(instructions, join(directory, "AGENTS.md"), constants.COPYFILE_EXCL);
  } catch (error) {
    if (error.code !== "EEXIST") throw error;
  }
}
