import { readFileSync, mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

const [source, modelPath, catalogPath] = process.argv.slice(2);
const packageRoot = join(source, "packages/ai");
const { createModelDataManifest, groupProviderModelData, readModelDataProviderIds, validateModelDataDirectory } = await import(pathToFileURL(join(packageRoot, "scripts/model-data.ts")));
const catalog = JSON.parse(readFileSync(catalogPath, "utf8"));
const overrides = JSON.parse(readFileSync(modelPath, "utf8"));
const providers = join(packageRoot, "src/providers");
const data = join(providers, "data");
mkdirSync(data, { recursive: true });
const structure = {};
const files = {};
for (const provider of readModelDataProviderIds(packageRoot)) {
  if (!Array.isArray(catalog[provider]) || catalog[provider].length === 0) {
    throw new Error(`Pinned model catalog has no models for ${provider}`);
  }
  const models = new Map(catalog[provider].map(model => [`${model.type}:${model.id}`, model]));
  for (const group of Object.values(overrides[provider] ?? {})) {
    for (const [identity, model] of Object.entries(group)) models.set(identity, model);
  }
  const grouped = groupProviderModelData(provider, Array.from(models.values()));
  const groups = grouped.groups;
  structure[provider] = grouped.structure;
  files[`${provider}.json`] = JSON.stringify(groups) + "\n";
  writeFileSync(join(data, `${provider}.json`), files[`${provider}.json`]);
}
writeFileSync(join(data, ".manifest.json"), JSON.stringify(createModelDataManifest(structure, files, "1970-01-01T00:00:00.000Z")) + "\n");
validateModelDataDirectory(structure, data);
