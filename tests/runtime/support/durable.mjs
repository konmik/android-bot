import { readFile } from "node:fs/promises";
import { isBuiltin, registerHooks } from "node:module";
import { isAbsolute } from "node:path";

const repository = new URL("../../../", import.meta.url);
const receipt = JSON.parse(await readFile(new URL("build/dependencies/environment.json", repository), "utf8"));
const dependencies = new URL("package.json", new URL(receipt.durableDependencies.path, repository)).href;

registerHooks({
  resolve(specifier, context, nextResolve) {
    if (isBuiltin(specifier) || specifier.startsWith(".") || specifier.startsWith("#") || isAbsolute(specifier) || URL.canParse(specifier) || context.parentURL?.includes("/node_modules/")) {
      return nextResolve(specifier, context);
    }
    return nextResolve(specifier, { ...context, parentURL: dependencies });
  },
});

await import(new URL("androidApp/build/generated/environment/source/packages/coding-agent/src/experimental/source-resolver.ts", repository));
