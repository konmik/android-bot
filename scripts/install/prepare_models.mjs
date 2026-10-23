import { readFileSync, readdirSync, mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

const [source, modelPath] = process.argv.slice(2);
const { createModelDataManifest, validateModelDataDirectory } = await import(pathToFileURL(join(source, "packages/ai/scripts/model-data.ts")));
const catalog = JSON.parse(readFileSync(modelPath, "utf8"));
const providers = join(source, "packages/ai/src/providers");
const data = join(providers, "data");
mkdirSync(data, { recursive: true });
const structure = {};
const files = {};
for (const file of readdirSync(providers).filter(file => file.endsWith(".models.ts")).sort()) {
  const provider = file.slice(0, -".models.ts".length);
  const groups = catalog[provider] ?? {};
  structure[provider] = Object.fromEntries(Object.entries(groups).flatMap(([api, models]) => Object.keys(models).map(model => [model, api])));
  files[`${provider}.json`] = JSON.stringify(groups) + "\n";
  writeFileSync(join(data, `${provider}.json`), files[`${provider}.json`]);
}
writeFileSync(join(data, ".manifest.json"), JSON.stringify(createModelDataManifest(structure, files, "1970-01-01T00:00:00.000Z")) + "\n");
validateModelDataDirectory(structure, data);
