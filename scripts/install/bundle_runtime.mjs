import { cpSync, existsSync, mkdirSync, readFileSync, readdirSync, realpathSync, symlinkSync, writeFileSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, join, relative, resolve, sep } from "node:path";
import { spawnSync } from "node:child_process";

async function main() {
  const [sourceArgument, dependenciesArgument, outputArgument, catalogArgument, projectArgument] = process.argv.slice(2);
  const source = resolve(sourceArgument);
  const dependencies = resolve(dependenciesArgument);
  const output = resolve(outputArgument);
  const project = resolve(projectArgument);
  const require = createRequire(join(dependencies, "package.json"));
  const { build, transform } = require("esbuild");
  const compilerPackage = require.resolve("typescript/package.json");
  const compiler = join(dirname(compilerPackage), JSON.parse(readFileSync(compilerPackage, "utf8")).bin.tsc);
  const nodeModules = join(source, "node_modules");
  mkdirSync(nodeModules, { recursive: true });
  for (const entry of readdirSync(join(dependencies, "node_modules"), { withFileTypes: true })) {
    if (entry.name.startsWith(".")) continue;
    const target = join(nodeModules, entry.name);
    if (!existsSync(target)) symlinkSync(join(dependencies, "node_modules", entry.name), target, "junction");
  }
  const packages = readdirSync(join(source, "packages"), { withFileTypes: true }).filter(entry => entry.isDirectory()).map(entry => {
    const directory = join(source, "packages", entry.name);
    const metadata = JSON.parse(readFileSync(join(directory, "package.json"), "utf8"));
    return { directory, metadata, guest: "/opt/pi/packages/" + entry.name };
  });
  for (const entry of packages) {
    const target = join(nodeModules, entry.metadata.name);
    mkdirSync(dirname(target), { recursive: true });
    if (!existsSync(target)) symlinkSync(entry.directory, target, "junction");
  }
  const hydrate = spawnSync(process.execPath, [join(source, "packages/ai/scripts/hydrate-model-catalog.ts"), resolve(catalogArgument)], { cwd: source, stdio: "inherit" });
  if (hydrate.status !== 0) throw new Error("Pi's declared offline model hydration failed.");
  for (const entry of packages) {
    const configuration = join(entry.directory, "tsconfig.build.json");
    if (!existsSync(configuration)) continue;
    const emitted = spawnSync(process.execPath, [compiler, "-p", configuration, "--noCheck", "--declarationMap", "false", "--sourceMap", "false", "--inlineSources", "false"], { cwd: source, stdio: "inherit" });
    if (emitted.status !== 0) throw new Error("Could not build the public distribution for " + entry.metadata.name);
    const shown = spawnSync(process.execPath, [compiler, "-p", configuration, "--showConfig"], { cwd: source, encoding: "utf8" });
    if (shown.status !== 0) throw new Error("Could not read the public build configuration for " + entry.metadata.name);
    const options = JSON.parse(shown.stdout).compilerOptions;
    const root = resolve(entry.directory, options.rootDir);
    const target = resolve(entry.directory, options.outDir);
    for (const asset of readdirSync(root, { recursive: true, withFileTypes: true })) {
      if (!asset.isFile() || /\.(?:[cm]?tsx?)$/.test(asset.name)) continue;
      const path = join(asset.parentPath, asset.name);
      const destination = join(target, relative(root, path));
      mkdirSync(dirname(destination), { recursive: true });
      cpSync(path, destination);
    }
  }
  const roots = [
    { path: resolve(project, "scripts/runtime/environment"), guest: "/opt/mybot" },
    { path: resolve(project, "agent"), guest: "/opt/mybot" },
    { path: source, guest: "/opt/pi" },
    { path: resolve(dependencies, "node_modules"), guest: "/opt/pi/node_modules" },
  ].map(entry => ({ ...entry, path: realpathSync(entry.path) })).sort((left, right) => right.path.length - left.path.length);
  mkdirSync(output, { recursive: true });
    const result = await build({
      absWorkingDir: project,
      entryPoints: ["host.mjs", "settings-worker.mjs", "worker.mjs"].map(name => join(project, "scripts/runtime/environment", name)),
      outdir: output,
      outExtension: { ".js": ".mjs" },
      entryNames: "[name]",
      chunkNames: "chunk-[hash]",
      bundle: true,
      splitting: true,
      format: "esm",
      platform: "node",
      target: "node26",
      tsconfigRaw: {},
      nodePaths: [nodeModules],
      treeShaking: true,
      minifyWhitespace: true,
      minifySyntax: true,
      metafile: true,
      external: ["bun", "bun:*", "*.node"],
      loader: { ".wasm": "file" },
      banner: { js: 'import { createRequire as runtimeCreateRequire } from "node:module"; const require = runtimeCreateRequire(import.meta.url);' },
      plugins: [{ name: "guest-assets", setup(context) {
        context.onResolve({ filter: /^\.\/(?:\.agents|extensions|workspace)\// }, args => {
          if (args.resolveDir === join(project, "scripts/runtime/environment")) return { path: resolve(project, "agent", args.path) };
        });
        context.onLoad({ filter: /\.[cm]?js$/ }, async args => {
          const path = realpathSync(args.path);
          const root = roots.find(entry => path === entry.path || path.startsWith(entry.path + sep));
          if (!root) throw new Error("Runtime input has no guest asset location: " + path);
          const guest = root.guest + "/" + relative(root.path, path).split(sep).join("/");
          const result = await transform(readFileSync(path, "utf8"), {
            loader: "js",
            target: "node26",
            sourcefile: path,
            define: {
              "import.meta.url": JSON.stringify(new URL("file://" + guest).href),
              "import.meta.dirname": JSON.stringify(dirname(guest).split(sep).join("/")),
              "import.meta.filename": JSON.stringify(guest),
              __dirname: JSON.stringify(dirname(guest).split(sep).join("/")),
              __filename: JSON.stringify(guest),
            },
          });
          return { contents: result.code, loader: "js", resolveDir: dirname(path) };
        });
      } }],
    });
    const typescriptInputs = Object.keys(result.metafile.inputs).filter(path => /\.[cm]?tsx?$/.test(path));
    if (typescriptInputs.length) throw new Error("Runtime bundles must use built JavaScript distributions: " + typescriptInputs.join(", "));
    for (const path of Object.keys(result.metafile.outputs).filter(path => path.endsWith(".mjs"))) {
      const contents = readFileSync(resolve(project, path), "utf8");
      if (contents.includes("source-resolver") || /new URL\(\s*(["'])[^"']+\.ts\1/.test(contents)) throw new Error("Runtime bundle retains a TypeScript loader or worker: " + path);
    }
  writeFileSync(join(output, "bundles.json"), JSON.stringify({ packages: packages.map(entry => ({ name: entry.metadata.name, directory: entry.guest })), build: result.metafile }));
  console.log("Prepared host, settings and conversation JavaScript bundles.");
}

await main();
