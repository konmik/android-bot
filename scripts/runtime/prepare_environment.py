import hashlib
import io
import json
import posixpath
from pathlib import Path, PurePosixPath
import shutil
import subprocess
import tarfile
import zipfile

from environment_inputs import PREFIX, library_name, normalize_elf


ROOT = Path(__file__).resolve().parents[2]
OUTPUT = ROOT / "androidApp/build/generated/environment"
COMMANDS = {"bin/proot": "libproot_exec.so", "libexec/proot/loader": "libproot_loader.so", "libexec/proot/loader32": "libproot_loader32.so"}


def checked(record):
    path = ROOT / record["path"]
    if not path.resolve().is_relative_to((ROOT / "vendor").resolve()):
        raise ValueError("Environment inputs must be under vendor")
    if hashlib.sha256(path.read_bytes()).hexdigest() != record["sha256"]:
        raise ValueError("Vendor checksum mismatch " + str(path))
    return path


def merge(files, archive, prefix=""):
    hardlinks = []
    for member in archive:
        name = posixpath.normpath(member.name.removeprefix("./")).strip("/")
        if name in ("", "."):
            continue
        if name.startswith("../") or "/../" in name:
            raise ValueError("Unsafe archive path")
        name = prefix + name
        base = posixpath.basename(name)
        if base == ".wh..wh..opq":
            parent = posixpath.dirname(name) + "/"
            for existing in list(files):
                if existing.startswith(parent):
                    del files[existing]
            continue
        if base.startswith(".wh."):
            removed = posixpath.join(posixpath.dirname(name), base[4:])
            for existing in list(files):
                if existing == removed or existing.startswith(removed + "/"):
                    del files[existing]
            continue
        if member.isdir():
            files[name] = ("directory", member.mode & 0o777, None)
        elif member.isfile():
            payload = archive.extractfile(member).read()
            mode = 0o755 if prefix == "opt/pi/" and payload.startswith(b"\x7fELF") else member.mode & 0o777
            files[name] = ("file", mode, payload)
        elif member.issym():
            target = member.linkname
            if target.startswith("/"):
                target = posixpath.relpath(target.lstrip("/"), posixpath.dirname(name) or ".")
            resolved = posixpath.normpath(posixpath.join(posixpath.dirname(name), target))
            if resolved == ".." or resolved.startswith("../"):
                raise ValueError("Guest link escapes root")
            files[name] = ("symlink", 0o777, target)
        elif member.islnk():
            hardlinks.append((name, prefix + member.linkname.removeprefix("./"), member.mode & 0o777))
    for name, target, mode in hardlinks:
        files[name] = ("file", mode, files[target][2])


def deb_archive(path):
    payload = path.read_bytes()
    offset = 8
    while offset + 60 <= len(payload):
        header = payload[offset:offset + 60]
        length = int(header[48:58])
        offset += 60
        if header[:16].decode().strip().startswith("data.tar"):
            return tarfile.open(fileobj=io.BytesIO(payload[offset:offset + length]), mode="r:*")
        offset += length + length % 2
    raise ValueError("Invalid vendor Debian package")


def main():
    pin = json.loads((ROOT / "scripts/runtime/environment.json").read_text())
    commands = json.loads((ROOT / "scripts/runtime/file-tools.json").read_text())["commands"]
    for field in ("durableSource", "durableCatalog", "durableDependencies", "dependencyLock"):
        checked(pin[field])
    if OUTPUT.exists():
        shutil.rmtree(OUTPUT)
    source = OUTPUT / "source"
    source.mkdir(parents=True, exist_ok=True)
    with tarfile.open(checked(pin["durableSource"])) as archive:
        archive.extractall(source)
    runtime = source / "packages/coding-agent/src/experimental/durable/runtime.ts"
    payload = runtime.read_text()
    patches = [
        ("\ttype EntryRecord,\n", "\ttype EntryRecord,\n\ttype Extension,\n"),
        ("export interface OpenDurableOptions {\n", "export interface OpenDurableOptions {\n\treadonly extensions?: readonly Extension[];\n"),
        ("\t\tregistry.install(Subagent);\n", "\t\tregistry.install(Subagent);\n\t\tfor (const extension of options.extensions ?? []) registry.install(extension);\n"),
    ]
    for before, after in patches:
        if payload.count(before) != 1:
            raise ValueError("Pinned Pi Durable extension integration changed")
        payload = payload.replace(before, after)
    runtime.write_text(payload)
    subprocess.run(["node", str(source / "packages/ai/scripts/hydrate-model-catalog.ts"), str(checked(pin["durableCatalog"]))], check=True)
    common = {}
    for path in sorted(source.rglob("*")):
        if path.is_file():
            common["opt/pi/" + path.relative_to(source).as_posix()] = ("file", 0o644, path.read_bytes())
    if "opt/pi/packages/coding-agent/src/experimental/durable/runtime.ts" not in common:
        raise ValueError("Pinned source is not Pi Durable")
    with tarfile.open(checked(pin["durableDependencies"])) as archive:
        merge(common, archive, "opt/pi/")
    for path in (ROOT / "scripts/runtime/environment").glob("*.mjs"):
        common["opt/mybot/" + path.name] = ("file", 0o644, path.read_bytes())
    for path in (ROOT / "agent/.agents/skills").rglob("*"):
        if path.is_file():
            payload = path.read_bytes()
            mode = 0o755 if payload.startswith(b"#!") else 0o644
            common["opt/mybot/.agents/skills/" + path.relative_to(ROOT / "agent/.agents/skills").as_posix()] = ("file", mode, payload)
    assets = OUTPUT / "assets/runtime/environment"
    assets.mkdir(parents=True, exist_ok=True)
    for license in pin["licenses"]:
        source = checked(license)
        target = assets / "licenses" / source.name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(source.read_bytes())
    architectures = {}
    for abi, architecture in pin["architectures"].items():
        files = {}
        for layer in architecture["layers"]:
            with tarfile.open(checked(layer)) as archive:
                merge(files, archive)
        excluded = ["usr/local/lib/node_modules", "opt/yarn-", "usr/local/bin/npm", "usr/local/bin/npx", "usr/local/bin/corepack", "usr/local/bin/yarn", "usr/local/bin/yarnpkg"]
        for path in list(files):
            if any(path == item or path.startswith(item + "/") or item.endswith("-") and path.startswith(item) for item in excluded):
                del files[path]
        files.update(common)
        files["etc/resolv.conf"] = ("file", 0o644, b"nameserver 8.8.8.8\nnameserver 1.1.1.1\n")
        for directory in ("sessions", "projects", "workspace", "root", "tmp", "credentials", "device-control", "dev", "proc", "sys"):
            files[directory] = ("directory", 0o755, None)
        for command in commands:
            if not any(path in files for path in ("usr/bin/" + command, "usr/local/bin/" + command, "bin/" + command)):
                raise ValueError("Missing required file command " + command)
        for forbidden in ("curl", "python", "python3", "pnpm", "fd", "tree", "npm", "npx", "yarn", "corepack"):
            if any(path in files for path in ("usr/bin/" + forbidden, "usr/local/bin/" + forbidden, "bin/" + forbidden)):
                raise ValueError("Unexpected optional command " + forbidden)
        for path in list(files):
            parent = posixpath.dirname(path)
            while parent:
                files.setdefault(parent, ("directory", 0o755, None))
                parent = posixpath.dirname(parent)
        entries = []
        archive_path = assets / (abi + ".zip")
        expanded = 0
        with zipfile.ZipFile(archive_path, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
            for path, (kind, mode, payload) in sorted(files.items()):
                entry = dict(path=path, kind=kind, mode=mode)
                if kind == "file":
                    info = zipfile.ZipInfo(path, (2000, 1, 1, 0, 0, 0))
                    info.compress_type = zipfile.ZIP_DEFLATED
                    archive.writestr(info, payload)
                    expanded += len(payload)
                    entry["size"] = len(payload)
                elif kind == "symlink":
                    entry["target"] = payload
                entries.append(entry)
        native = OUTPUT / "jniLibs" / abi
        native.mkdir(parents=True, exist_ok=True)
        for package in architecture["proot"]:
            with deb_archive(checked(package)) as archive:
                for member in archive:
                    path = member.name.removeprefix("./").removeprefix(PREFIX)
                    if not member.isfile():
                        continue
                    if path in COMMANDS or path.startswith("lib/") and ".so" in path:
                        payload = archive.extractfile(member).read()
                        name = COMMANDS.get(path, library_name(PurePosixPath(path).name))
                        if path not in ("libexec/proot/loader", "libexec/proot/loader32"):
                            payload, _ = normalize_elf(payload)
                        (native / name).write_bytes(payload)
                    elif path.startswith("share/doc/"):
                        target = assets / "licenses" / abi / path.removeprefix("share/doc/")
                        target.parent.mkdir(parents=True, exist_ok=True)
                        target.write_bytes(archive.extractfile(member).read())
        index_path = assets / (abi + "-entries.json")
        index_path.write_text(json.dumps(entries, separators=(",", ":")))
        architectures[abi] = dict(assetPath="runtime/environment/" + archive_path.name, sha256=hashlib.sha256(archive_path.read_bytes()).hexdigest(), indexPath="runtime/environment/" + index_path.name, indexSha256=hashlib.sha256(index_path.read_bytes()).hexdigest(), expandedBytes=expanded, entries=len(entries))
        print(f"Prepared {abi}, {len(entries)} entries, {archive_path.stat().st_size} compressed bytes")
    identity = hashlib.sha256(json.dumps(dict(inputs=pin, artifacts=architectures), sort_keys=True).encode()).hexdigest()
    manifest = dict(schemaVersion=1, environmentId=identity, durableRevision=pin["durableRevision"], architectures=architectures)
    (assets / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print("Environment " + identity)


if __name__ == "__main__":
    main()
