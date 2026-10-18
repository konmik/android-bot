import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import urllib.request

from environment_inputs import ARCHITECTURES, REPOSITORY, package_index, package_payload
from acquire_file_tools import acquire as acquire_file_tools


ROOT = Path(__file__).resolve().parents[2]
VENDOR = ROOT / "vendor/agent-environment"
REVISION = "2ee5c1e56d51694d113c3f1f1c9c2d7386cbfacd"


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def record(path, **fields):
    return dict(path=path.relative_to(ROOT).as_posix(), sha256=digest(path), **fields)


def main():
    VENDOR.mkdir(parents=True, exist_ok=True)
    images = json.loads((ROOT / "scripts/runtime/node-image.json").read_text())
    token = json.load(urllib.request.urlopen("https://auth.docker.io/token?service=registry.docker.io&scope=repository:library/node:pull"))["token"]
    architectures = {}
    for abi, arch in ARCHITECTURES.items():
        platform = images["platforms"]["amd64" if arch == "x86_64" else "arm64"]
        layers = []
        for layer in platform["manifest"]["layers"]:
            sha = layer["digest"].split(":")[1]
            target = VENDOR / "oci" / sha
            target.parent.mkdir(parents=True, exist_ok=True)
            cached = ROOT / "temp/agent-environment/image-layers" / (sha + ".tar.gz")
            if not target.exists():
                if cached.exists():
                    shutil.copyfile(cached, target)
                else:
                    request = urllib.request.Request("https://registry-1.docker.io/v2/library/node/blobs/sha256:" + sha, headers={"Authorization": "Bearer " + token})
                    with urllib.request.urlopen(request, timeout=120) as response, target.open("wb") as output:
                        shutil.copyfileobj(response, output)
            if digest(target) != sha:
                raise ValueError("OCI digest mismatch")
            layers.append(record(target))
        packages = package_index(arch)
        pending = ["proot"]
        selected = {}
        cache = VENDOR / "proot" / abi
        cache.mkdir(parents=True, exist_ok=True)
        while pending:
            name = pending.pop()
            if name in selected or name == "termux-tools":
                continue
            package = packages[name]
            with package_payload(package, cache):
                pass
            path = cache / Path(package.filename).name.replace(":", "_")
            selected[name] = record(path, name=name, version=package.version, url=REPOSITORY + package.filename)
            pending.extend(package.dependencies)
        architectures[abi] = dict(image="node:26.12.0-bookworm-slim", manifestDigest=platform["digest"], layers=layers, proot=list(selected.values()))
    acquire_file_tools(architectures)
    source = VENDOR / "durable.tar"
    with source.open("wb") as output:
        subprocess.run(["git", "-C", str(ROOT / "vendor/pi-durable"), "archive", REVISION], stdout=output, check=True)
    work = VENDOR / "prepared-source"
    work.mkdir(exist_ok=True)
    with tarfile.open(source) as archive:
        archive.extractall(work)
    dependencies = {}
    for package in (work / "packages").glob("*/package.json"):
        manifest = json.loads(package.read_text(encoding="utf-8"))
        if package.parent.name in ["coding-agent", "tui", "mcp", "ai", "telemetry", "chord", "codemode", "durable", "env", "agent"]:
            for name, version in manifest.get("dependencies", {}).items():
                if not name.startswith("@earendil-works/"):
                    if name in dependencies and dependencies[name] != version:
                        raise ValueError("Dependency version conflict " + name)
                    dependencies[name] = version
    install = VENDOR / "dependencies"
    install.mkdir(exist_ok=True)
    (install / "package.json").write_text(json.dumps(dict(private=True, type="module", dependencies=dependencies), indent=2) + "\n")
    (install / ".npmrc").write_text("node-linker=hoisted\nignore-scripts=true\n")
    (install / "pnpm-workspace.yaml").write_text("supportedArchitectures:\n  os: [linux, win32]\n  cpu: [x64, arm64]\n")
    subprocess.run(["cmd", "/c", "pnpm install --ignore-scripts --no-frozen-lockfile"] if os.name == "nt" else ["pnpm", "install", "--ignore-scripts", "--no-frozen-lockfile"], cwd=install, check=True)
    dependency_archive = VENDOR / "dependencies.tar.gz"
    with tarfile.open(dependency_archive, "w:gz") as archive:
        for path in sorted((install / "node_modules").rglob("*")):
            relative = path.relative_to(install).as_posix()
            if "/.bin/" in relative or path.name == ".bin" or path.suffix in (".node", ".exe") or "/@esbuild/win32-" in relative or "/@esbuild/darwin-" in relative:
                continue
            if path.is_symlink():
                target = path.resolve()
                if not target.is_relative_to((install / "node_modules").resolve()):
                    raise ValueError("External runtime dependency link " + relative)
                entry = tarfile.TarInfo(relative)
                entry.type = tarfile.SYMTYPE
                entry.linkname = os.path.relpath(target, path.parent).replace("\\", "/")
                entry.mode = 0o777
                archive.addfile(entry)
            elif path.is_file():
                archive.add(path, arcname=relative, recursive=False)
    catalog = VENDOR / "model-catalog.json"
    if not catalog.exists():
        url = "https://pi.dev/api/models/revisions/sha256-ffa3e98626230f378f80200debb736c4a2238b5f2ba246a92cfc7d8e19604678?types=chat,image,classifier"
        with urllib.request.urlopen(url, timeout=120) as response:
            catalog.write_bytes(response.read())
    if digest(catalog) != "ffa3e98626230f378f80200debb736c4a2238b5f2ba246a92cfc7d8e19604678":
        raise ValueError("Model catalog digest mismatch")
    licenses = []
    for name, url in [
        ("proot-COPYING", "https://raw.githubusercontent.com/termux/proot/master/COPYING"),
        ("talloc-notices.h", "https://raw.githubusercontent.com/samba-team/samba/master/lib/talloc/talloc.h"),
    ]:
        path = VENDOR / "licenses" / name
        path.parent.mkdir(parents=True, exist_ok=True)
        if not path.exists():
            with urllib.request.urlopen(url, timeout=120) as response:
                path.write_bytes(response.read())
        licenses.append(record(path, url=url))
    manifest = dict(schemaVersion=1, durableRevision=REVISION, durableSource=record(source), durableCatalog=record(catalog), durableDependencies=record(dependency_archive), dependencyLock=record(install / "pnpm-lock.yaml"), licenses=licenses, architectures=architectures)
    (ROOT / "scripts/runtime/environment.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print("Pinned environment inputs under vendor/agent-environment")


if __name__ == "__main__":
    main()
