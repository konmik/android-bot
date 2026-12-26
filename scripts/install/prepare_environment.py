import argparse
import hashlib
import io
import json
import os
import posixpath
import re
import shutil
import subprocess
import tarfile
import zipfile
from pathlib import Path, PurePosixPath
from types import MappingProxyType

from environment_inputs import PREFIX, library_name, normalize_elf

ROOT = Path(__file__).resolve().parents[2]
CACHE = ROOT / "build/dependencies"
OUTPUT = ROOT / "androidApp/build/generated/environment"
COMMANDS = {
    "bin/proot": "libproot_exec.so",
    "libexec/proot/loader": "libproot_loader.so",
    "libexec/proot/loader32": "libproot_loader32.so",
}


def win_long_path(path):
    resolved = str(Path(path).resolve())
    if os.name == "nt" and not resolved.startswith("\\\\?\\"):
        return "\\\\?\\" + resolved
    return resolved


def raise_walk_error(error):
    raise error


def extract_archive(archive, root):
    root_path = Path(win_long_path(root))
    for member in archive:
        parts = PurePosixPath(member.name).parts
        if not parts or parts == (".",):
            continue
        target = root_path.joinpath(*parts)
        if member.isdir():
            target.mkdir(parents=True, exist_ok=True)
        elif member.isfile():
            target.parent.mkdir(parents=True, exist_ok=True)
            with archive.extractfile(member) as src, target.open("wb") as dst:
                shutil.copyfileobj(src, dst)


def checked(record):
    path = ROOT / record["path"]
    if not path.resolve().is_relative_to(CACHE.resolve()):
        raise ValueError("Environment inputs must be under build/dependencies")
    if hashlib.sha256(path.read_bytes()).hexdigest() != record["sha256"]:
        raise ValueError("Dependency checksum mismatch " + str(path))
    return path


def merge(files, archive, prefix="", aliases=None):
    hardlinks = []
    for member in archive:
        name = posixpath.normpath(member.name.removeprefix("./")).strip("/")
        if name in ("", "."):
            continue
        if name.startswith("../") or "/../" in name:
            raise ValueError("Unsafe archive path")
        if aliases:
            root, separator, tail = name.partition("/")
            name = aliases.get(root, root) + separator + tail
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
            mode = (
                0o755
                if prefix == "opt/pi/" and payload.startswith(b"\x7fELF")
                else member.mode & 0o777
            )
            files[name] = ("file", mode, payload)
        elif member.issym():
            target = member.linkname
            if target.startswith("/"):
                target = posixpath.relpath(
                    target.lstrip("/"), posixpath.dirname(name) or "."
                )
            resolved = posixpath.normpath(
                posixpath.join(posixpath.dirname(name), target)
            )
            if resolved == ".." or resolved.startswith("../"):
                raise ValueError("Guest link escapes root")
            files[name] = ("symlink", 0o777, target)
        elif member.islnk():
            target = member.linkname.removeprefix("./")
            if aliases:
                root, separator, tail = target.partition("/")
                target = aliases.get(root, root) + separator + tail
            hardlinks.append((name, prefix + target, member.mode & 0o777))
    for name, target, mode in hardlinks:
        files[name] = ("file", mode, files[target][2])


def deb_archive(path):
    payload = path.read_bytes()
    offset = 8
    while offset + 60 <= len(payload):
        header = payload[offset : offset + 60]
        length = int(header[48:58])
        offset += 60
        if header[:16].decode().strip().startswith("data.tar"):
            return tarfile.open(
                fileobj=io.BytesIO(payload[offset : offset + length]), mode="r:*"
            )
        offset += length + length % 2
    raise ValueError("Invalid Debian package")


def render_markdown(path, payload, variables):
    def substitute(match):
        name = match.group(1)
        if name not in variables:
            raise ValueError(f"Unknown Markdown variable {name} in {path}")
        return variables[name]

    return re.sub(
        r"\{\{\s*([A-Za-z_][A-Za-z0-9_]*)\s*\}\}",
        substitute,
        payload.decode("utf-8"),
    ).encode("utf-8")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--app-name", required=True)
    parser.add_argument("--output", type=Path, default=OUTPUT)
    parser.add_argument("--runtime-entry", type=Path)
    args = parser.parse_args()
    if not args.app_name.strip():
        parser.error("--app-name must not be empty")
    variables = MappingProxyType({"APP_NAME": args.app_name})
    output = args.output.resolve()
    build = (ROOT / "androidApp/build").resolve()
    if output == build or not output.is_relative_to(build):
        raise ValueError("Environment output must be inside androidApp/build")
    manifest_path = CACHE / "environment.json"
    if not manifest_path.exists():
        raise ValueError("Run ./install.ps1 before building the app")
    pin = json.loads(manifest_path.read_text())
    for name, expected in pin["setupInputs"].items():
        if (
            hashlib.sha256((ROOT / "scripts/install" / name).read_bytes()).hexdigest()
            != expected
        ):
            raise ValueError("Dependency configuration changed; run ./install.ps1")
    commands = json.loads((ROOT / "scripts/install/environment.json").read_text())[
        "requiredCommands"
    ]
    for field in ("durableSource", "durableDependencies", "modelCatalog"):
        checked(pin[field])
    if output.exists():
        shutil.rmtree(win_long_path(output))
    source = output / "source"
    source.mkdir(parents=True, exist_ok=True)
    source_root = Path(win_long_path(source))
    with tarfile.open(checked(pin["durableSource"])) as archive:
        extract_archive(archive, source)
    bundles = output / "bundles"
    subprocess.run(
        [
            "node",
            str(ROOT / "scripts/install/bundle_runtime.mjs"),
            str(source),
            str(checked(pin["durableDependencies"]).parent),
            str(bundles),
            str(checked(pin["modelCatalog"])),
            str(ROOT),
        ],
        check=True,
    )
    common = {}
    for directory, directories, filenames in os.walk(source_root, onerror=raise_walk_error):
        directories[:] = [name for name in directories if name != "node_modules"]
        for name in sorted(filenames):
            path = Path(directory) / name
            if path.suffix in (".ts", ".tsx", ".mts", ".cts") and not path.name.endswith((".d.ts", ".d.mts", ".d.cts")):
                continue
            common["opt/pi/" + path.relative_to(source_root).as_posix()] = (
                "file",
                0o644,
                path.read_bytes(),
            )
    with tarfile.open(checked(pin["durableDependencies"])) as archive:
        merge(common, archive, "opt/pi/")
    for path in sorted((ROOT / "scripts/runtime/environment").iterdir()):
        if path.suffix != ".mjs":
            continue
        common["opt/com.zoffl.android.bot/" + path.name] = ("file", 0o644, path.read_bytes())
    if entry := args.runtime_entry:
        common["opt/com.zoffl.android.bot/" + entry.name] = ("file", 0o644, entry.read_bytes())
    bundle_metadata = json.loads((bundles / "bundles.json").read_text())
    for package in bundle_metadata["packages"]:
        link = "opt/pi/node_modules/" + package["name"]
        common[link] = (
            "symlink",
            0o777,
            posixpath.relpath(package["directory"].lstrip("/"), posixpath.dirname(link)),
        )
    common["opt/com.zoffl.android.bot/node_modules"] = ("symlink", 0o777, "../pi/node_modules")
    for path in sorted(bundles.iterdir()):
        if path.is_file() and path.name != "bundles.json":
            common["opt/com.zoffl.android.bot/" + path.name] = ("file", 0o644, path.read_bytes())
    for path in (ROOT / "agent/workspace").rglob("*"):
        if path.is_file():
            payload = path.read_bytes()
            mode = 0o755 if payload.startswith(b"#!") else 0o644
            common[
                "opt/com.zoffl.android.bot/workspace/"
                + path.relative_to(ROOT / "agent/workspace").as_posix()
            ] = ("file", mode, payload)
    for path in (ROOT / "agent/.agents/skills").rglob("*"):
        if path.is_file():
            payload = path.read_bytes()
            mode = 0o755 if payload.startswith(b"#!") else 0o644
            common[
                "opt/com.zoffl.android.bot/.agents/skills/"
                + path.relative_to(ROOT / "agent/.agents/skills").as_posix()
            ] = ("file", mode, payload)
    for manifest in sorted((ROOT / "agent/extensions").glob("*/package.json")):
        package = manifest.parent
        metadata = json.loads(manifest.read_text())
        for name in ["package.json", *metadata["files"]]:
            entry = package / name
            for path in sorted(entry.rglob("*")) if entry.is_dir() else [entry]:
                if path.is_file():
                    common[
                        "opt/com.zoffl.android.bot/extensions/"
                        + package.name
                        + "/"
                        + path.relative_to(package).as_posix()
                    ] = ("file", 0o644, path.read_bytes())
    for path, (kind, mode, payload) in common.items():
        if kind == "file" and path.startswith("opt/com.zoffl.android.bot/") and path.lower().endswith(".md"):
            common[path] = (kind, mode, render_markdown(path, payload, variables))
    assets = output / "assets/runtime/environment"
    assets.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(
        ROOT / "agent/.agents/skills/web-search/providers.json",
        output / "assets/search-providers.json",
    )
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
        aliases = {
            path: posixpath.normpath(payload).lstrip("/")
            for path, (kind, mode, payload) in files.items()
            if "/" not in path and kind == "symlink"
        }
        for package in architecture["guestPackages"]:
            with deb_archive(checked(package)) as archive:
                merge(files, archive, aliases=aliases)
        certificates = [
            payload
            for path, (kind, mode, payload) in sorted(files.items())
            if path.startswith("usr/share/ca-certificates/")
            and path.endswith(".crt")
            and kind == "file"
        ]
        if not certificates:
            raise ValueError("Locked packages contain no CA certificates")
        files["etc/ssl/certs/ca-certificates.crt"] = (
            "file",
            0o644,
            b"\n".join(certificates),
        )
        excluded = [
            "usr/local/lib/node_modules",
            "opt/yarn-",
            "usr/local/bin/npm",
            "usr/local/bin/npx",
            "usr/local/bin/corepack",
            "usr/local/bin/yarn",
            "usr/local/bin/yarnpkg",
        ]
        for path in list(files):
            if any(
                path == item
                or path.startswith(item + "/")
                or item.endswith("-")
                and path.startswith(item)
                for item in excluded
            ):
                del files[path]
        files.update(common)
        files["etc/resolv.conf"] = (
            "file",
            0o644,
            b"nameserver 8.8.8.8\nnameserver 1.1.1.1\n",
        )
        for directory in (
            "sessions",
            "projects",
            "workspace",
            "root",
            "tmp",
            "credentials",
            "device-control",
            "dev",
            "proc",
            "sys",
        ):
            files[directory] = ("directory", 0o755, None)
        for command in commands:
            if not any(
                path in files
                for path in (
                    "usr/bin/" + command,
                    "usr/local/bin/" + command,
                    "bin/" + command,
                )
            ):
                raise ValueError("Missing required file command " + command)
        for path in list(files):
            parent = posixpath.dirname(path)
            while parent:
                files.setdefault(parent, ("directory", 0o755, None))
                parent = posixpath.dirname(parent)
        entries = []
        archive_path = assets / (abi + ".zip")
        expanded = 0
        temporary_archive = archive_path.with_suffix(".zip.tmp")
        with zipfile.ZipFile(
            temporary_archive, "w", zipfile.ZIP_DEFLATED, compresslevel=6
        ) as archive:
            for path, (kind, mode, payload) in sorted(files.items()):
                entry = {"path": path, "kind": kind, "mode": mode}
                if kind == "file":
                    info = zipfile.ZipInfo(path, (2000, 1, 1, 0, 0, 0))
                    info.compress_type = zipfile.ZIP_DEFLATED
                    archive.writestr(info, payload)
                    expanded += len(payload)
                    entry["size"] = len(payload)
                elif kind == "symlink":
                    entry["target"] = payload
                entries.append(entry)
        temporary_archive.replace(archive_path)
        native = output / "jniLibs" / abi
        native.mkdir(parents=True, exist_ok=True)
        for package in architecture["proot"]:
            with deb_archive(checked(package)) as archive:
                for member in archive:
                    path = member.name.removeprefix("./").removeprefix(PREFIX)
                    if not member.isfile():
                        continue
                    if path in COMMANDS or path.startswith("lib/") and ".so" in path:
                        payload = archive.extractfile(member).read()
                        name = COMMANDS.get(
                            path, library_name(PurePosixPath(path).name)
                        )
                        if path not in (
                            "libexec/proot/loader",
                            "libexec/proot/loader32",
                        ):
                            payload, _ = normalize_elf(payload)
                        (native / name).write_bytes(payload)
                    elif path.startswith("share/doc/"):
                        target = (
                            assets / "licenses" / abi / path.removeprefix("share/doc/")
                        )
                        target.parent.mkdir(parents=True, exist_ok=True)
                        target.write_bytes(archive.extractfile(member).read())
        index_path = assets / (abi + "-entries.json")
        index_path.write_text(json.dumps(entries, separators=(",", ":")))
        architectures[abi] = {
            "assetPath": "runtime/environment/" + archive_path.name,
            "sha256": hashlib.sha256(archive_path.read_bytes()).hexdigest(),
            "indexPath": "runtime/environment/" + index_path.name,
            "indexSha256": hashlib.sha256(index_path.read_bytes()).hexdigest(),
            "expandedBytes": expanded,
            "entries": len(entries),
        }
        print(
            f"Prepared {abi}, {len(entries)} entries, {archive_path.stat().st_size} compressed bytes"
        )
    identity = hashlib.sha256(
        json.dumps({"inputs": pin, "artifacts": architectures}, sort_keys=True).encode()
    ).hexdigest()
    manifest = {
        "schemaVersion": 1,
        "environmentId": identity,
        "durableRevision": pin["durableRevision"],
        "architectures": architectures,
    }
    temporary_manifest = assets / "manifest.json.tmp"
    temporary_manifest.write_text(json.dumps(manifest, indent=2) + "\n")
    temporary_manifest.replace(assets / "manifest.json")
    print("Environment " + identity)


if __name__ == "__main__":
    main()
