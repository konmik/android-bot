#!/usr/bin/env node
import { readFileSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";
import { extractDaisymaidBlock, renderDaisymaid } from "./index.js";

type CliCommand =
  | { readonly kind: "help" }
  | {
      readonly kind: "render";
      readonly inputPath: string | undefined;
      readonly outputPath: string | undefined;
    };

function parseCliArgs(argv: readonly string[]): CliCommand {
  let inputPath: string | undefined;
  let outputPath: string | undefined;

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === undefined) {
      continue;
    }
    if (arg === "-h" || arg === "--help") {
      return { kind: "help" };
    }
    if (arg === "-o" || arg === "--output") {
      const next = argv[i + 1];
      if (!next) {
        throw new Error("Missing path after -o/--output");
      }
      outputPath = next;
      i++;
      continue;
    }
    if (arg.startsWith("-")) {
      throw new Error(`Unknown option: ${arg}`);
    }
    if (inputPath !== undefined) {
      throw new Error(`Unexpected extra argument: ${arg}`);
    }
    inputPath = arg;
  }

  return { kind: "render", inputPath, outputPath };
}

function readDiagramSource(inputPath: string | undefined): string {
  if (inputPath !== undefined) {
    const absPath = resolve(inputPath);
    const raw = readFileSync(absPath, "utf8");
    if (absPath.toLowerCase().endsWith(".md")) {
      const block = extractDaisymaidBlock(raw);
      if (block === null) {
        throw new Error(`No daisymaid fenced code block found in ${inputPath}`);
      }
      return block;
    }
    return raw;
  }
  return readFileSync(0, "utf8");
}

function main(): void {
  const command = parseCliArgs(process.argv.slice(2));
  if (command.kind === "help") {
    process.stdout.write("Usage: daisymaid [input-file] [-o output.html]\n");
    return;
  }
  const source = readDiagramSource(command.inputPath);
  const html = renderDaisymaid(source);
  if (command.outputPath !== undefined) {
    writeFileSync(resolve(command.outputPath), html, "utf8");
  } else {
    process.stdout.write(html);
  }
}

try {
  main();
} catch (err: unknown) {
  const message = err instanceof Error ? err.message : String(err);
  process.stderr.write(`daisymaid error: ${message}\n`);
  process.exit(1);
}
