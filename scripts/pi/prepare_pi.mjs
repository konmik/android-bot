import { cp, mkdir, readFile, writeFile } from "node:fs/promises";
import { createRequire, isBuiltin } from "node:module";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";

const root = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
const generated = join(root, "androidApp/build/generated/pi-runtime");
const pin = JSON.parse(await readFile(new URL("./source.json", import.meta.url), "utf8"));
const sourceDirectory = join(generated, "source");
const archivePath = join(sourceDirectory, "pi-durable.tar.gz");
const vendor = join(sourceDirectory, `pi-${pin.commit}`);
await mkdir(sourceDirectory, { recursive: true });
let archive;
try {
  archive = await readFile(archivePath);
} catch (error) {
  if (error.code !== "ENOENT") throw error;
  const response = await fetch(pin.archive);
  if (!response.ok) throw new Error(`Could not download pi-durable source (${response.status})`);
  archive = Buffer.from(await response.arrayBuffer());
}
if (createHash("sha256").update(archive).digest("hex") !== pin.sha256) {
  throw new Error("pi-durable source archive does not match its pinned checksum");
}
await writeFile(archivePath, archive);
const extraction = spawnSync("tar", ["-xzf", archivePath, "-C", sourceDirectory], { stdio: "inherit" });
if (extraction.status !== 0) throw new Error("Could not extract pi-durable source");
const catalogPin = JSON.parse(await readFile(join(vendor, "nix/model-catalog.json"), "utf8"));
const catalogPath = join(sourceDirectory, `${catalogPin.revision}.json`);
let catalog;
try {
  catalog = await readFile(catalogPath);
} catch (error) {
  if (error.code !== "ENOENT") throw error;
  const response = await fetch(`https://pi.dev/api/models/revisions/${catalogPin.revision}?types=chat,image,classifier`);
  if (!response.ok) throw new Error(`Could not download pi-durable model catalog (${response.status})`);
  catalog = Buffer.from(await response.arrayBuffer());
}
if (`sha256-${createHash("sha256").update(catalog).digest("hex")}` !== catalogPin.revision) {
  throw new Error("pi-durable model catalog does not match its pinned checksum");
}
await writeFile(catalogPath, catalog);
const hydration = spawnSync(process.execPath, [join(vendor, "packages/ai/scripts/hydrate-model-catalog.ts"), catalogPath], { stdio: "inherit" });
if (hydration.status !== 0) throw new Error("Could not prepare pi-durable model catalog");
const source = join(vendor, "packages/coding-agent/src");
const output = join(generated, "assets/pi-runtime/pi");
const bundle = join(output, "dist/bundle");
const dependencyDirectory = join(generated, "dependencies");
const dependencies = {};
for (const workspace of ["coding-agent", "tui", "mcp", "ai", "telemetry", "chord", "codemode", "durable", "env", "agent"]) {
  const manifest = JSON.parse(await readFile(join(vendor, "packages", workspace, "package.json"), "utf8"));
  for (const [name, version] of Object.entries(manifest.dependencies ?? {})) {
    if (name.startsWith("@earendil-works/")) continue;
    if (dependencies[name] && dependencies[name] !== version) throw new Error(`Conflicting dependency ${name}`);
    dependencies[name] = version;
  }
}
const workspaceManifest = JSON.parse(await readFile(join(vendor, "package.json"), "utf8"));
dependencies.esbuild = workspaceManifest.devDependencies.esbuild;
await mkdir(dependencyDirectory, { recursive: true });
await writeFile(join(dependencyDirectory, "package.json"), JSON.stringify({ private: true, dependencies }));
const install = process.platform === "win32"
  ? spawnSync(process.env.ComSpec ?? "cmd.exe", ["/d", "/s", "/c", "pnpm install --ignore-scripts --no-frozen-lockfile"], { cwd: dependencyDirectory, stdio: "inherit" })
  : spawnSync("pnpm", ["install", "--ignore-scripts", "--no-frozen-lockfile"], { cwd: dependencyDirectory, stdio: "inherit" });
if (install.status !== 0) throw new Error("Could not install pi-durable build dependencies");
const require = createRequire(join(dependencyDirectory, "package.json"));
const { build } = require("esbuild");
const external = ["@silvia-odwyer/photon-node", "jiti", "jiti/static", "bufferutil", "utf-8-validate", "kerberos", "supports-color"];
const options = {
  absWorkingDir: vendor,
  bundle: true,
  platform: "node",
  format: "esm",
  target: "node22.19",
  tsconfig: join(vendor, "tsconfig.json"),
  nodePaths: [join(dependencyDirectory, "node_modules")],
  define: { PI_BUNDLED_NODE: "true" },
  external,
  legalComments: "none",
  ignoreAnnotations: true,
  minify: true,
  metafile: true,
  outdir: bundle,
  banner: { js: 'import { createRequire as __piCreateRequire } from "node:module"; const require = __piCreateRequire(import.meta.url);' },
  plugins: [{
    name: "https-proxy-agent-export",
    setup(builder) {
      builder.onResolve({ filter: /^https-proxy-agent$/ }, args => args.kind === "dynamic-import" ? { path: args.path, namespace: "proxy-export" } : undefined);
      builder.onLoad({ filter: /.*/, namespace: "proxy-export" }, () => ({ contents: 'export { HttpsProxyAgent } from "https-proxy-agent";', resolveDir: vendor }));
    },
  }],
};

await mkdir(bundle, { recursive: true });
const entryPoints = {
  "rpc-entry": join(source, "rpc-entry.ts"),
  "image-resize-worker": join(source, "utils/image-resize-worker.ts"),
  "bedrock-converse-stream": join(vendor, "packages/ai/src/api/bedrock-converse-stream.ts"),
};
const oauthDirectory = join(vendor, "packages/ai/src/auth/oauth");
const oauthLoader = await readFile(join(oauthDirectory, "load.ts"), "utf8");
for (const match of oauthLoader.matchAll(/importOAuthModule\("\.\/([^"]+)\.ts"\)/g)) {
  entryPoints[match[1]] = join(oauthDirectory, `${match[1]}.ts`);
}
const result = await build({ ...options, entryPoints });
for (const artifact of Object.values(result.metafile.outputs)) {
  for (const dependency of artifact.imports) {
    if (dependency.external && !isBuiltin(dependency.path) && !external.includes(dependency.path)) {
      throw new Error(`Unexpected runtime dependency ${dependency.path}`);
    }
  }
}
await build({ ...options, banner: undefined, entryPoints: { "codemode-worker": join(source, "extensions/codemode/worker.ts") } });
await cp(join(vendor, "packages/coding-agent/package.json"), join(output, "package.json"));
await cp(join(vendor, "LICENSE"), join(output, "LICENSE"));
await cp(join(root, "scripts/pi/skills"), join(output, "skills"), { recursive: true });
await cp(join(source, "modes/interactive/theme"), join(output, "dist/modes/interactive/theme"), { recursive: true });
await cp(join(source, "modes/interactive/assets"), join(output, "dist/modes/interactive/assets"), { recursive: true });
await cp(join(source, "core/export-html"), join(output, "dist/core/export-html"), {
  recursive: true,
  filter: path => !path.endsWith(".ts"),
});
for (const name of ["quickjs-wasi", "jiti", "@silvia-odwyer/photon-node"]) {
  const packageRoot = dirname(require.resolve(`${name}/package.json`));
  await cp(packageRoot, join(output, "node_modules", name), { recursive: true });
}
console.log(`Prepared pi-durable runtime in ${output}`);
