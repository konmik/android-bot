import argparse
import gzip
import hashlib
import json
import os
import shutil
import subprocess
import tarfile
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SETUP = ROOT / "scripts/install"
DEPENDENCIES = ROOT / "agent/dependencies"
CACHE = ROOT / "build/dependencies"
DEPENDENCY_FILES = ("package.json", "pnpm-lock.yaml", "pnpm-workspace.yaml")


def win_long_path(path):
    resolved = str(Path(path).resolve())
    if os.name == "nt" and not resolved.startswith("\\\\?\\"):
        return "\\\\?\\" + resolved
    return resolved


def raise_walk_error(error):
    raise error


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def record(path, **fields):
    return dict(path=path.relative_to(ROOT).as_posix(), sha256=digest(path), **fields)


def write_json(path, value):
    temporary = path.with_name(path.name + ".tmp")
    temporary.write_text(json.dumps(value, indent=2) + "\n")
    temporary.replace(path)


def download(url, target, expected, headers=None):
    target.parent.mkdir(parents=True, exist_ok=True)
    if target.exists() and digest(target) == expected:
        return
    print("Downloading " + target.name, flush=True)
    temporary = target.with_name(target.name + ".download")
    request = urllib.request.Request(url, headers=headers() if headers else {})
    with (
        urllib.request.urlopen(request, timeout=120) as response,
        temporary.open("wb") as output,
    ):
        shutil.copyfileobj(response, output)
    if digest(temporary) != expected:
        raise ValueError("Download checksum mismatch " + url)
    temporary.replace(target)


def host_tools_complete(install):
    compiler = install / "node_modules/typescript/package.json"
    types = install / "node_modules/@types/node/package.json"
    bundler = install / "node_modules/esbuild/package.json"
    if not all(path.is_file() for path in (compiler, types, bundler)):
        return False
    try:
        binary = compiler.parent / json.loads(compiler.read_text())["bin"]["tsc"]
        commands = (
            ["node", str(binary), "--version"],
            ["node", "-e", "require('esbuild').transformSync('1')"],
        )
        return all(
            subprocess.run(command, cwd=install, capture_output=True).returncode == 0
            for command in commands
        )
    except (OSError, ValueError, KeyError):
        return False


def dependencies():
    inputs = {name: digest(DEPENDENCIES / name) for name in DEPENDENCY_FILES}
    inputs["acquire_environment.py"] = digest(Path(__file__))
    key = hashlib.sha256(json.dumps(inputs, sort_keys=True).encode()).hexdigest()[:16]
    install = CACHE / "dependencies" / key
    install.mkdir(parents=True, exist_ok=True)
    target = install / "dependencies.tar.gz"
    receipt = install / "archive.json"
    if receipt.exists() and target.exists():
        previous = json.loads(receipt.read_text())
        if digest(target) == previous["sha256"] and host_tools_complete(install):
            return previous
    for name in DEPENDENCY_FILES:
        shutil.copyfile(DEPENDENCIES / name, install / name)
    command = ["pnpm", "install", "--ignore-scripts", "--frozen-lockfile", "--force"]
    subprocess.run(
        ["cmd", "/c"] + command if os.name == "nt" else command, cwd=install, check=True
    )
    if not host_tools_complete(install):
        raise ValueError("Pinned runtime build tools are incomplete after installation")
    temporary = target.with_name(target.name + ".tmp")
    with (
        temporary.open("wb") as output,
        gzip.GzipFile(filename="", mode="wb", fileobj=output, mtime=0) as compressed,
        tarfile.open(fileobj=compressed, mode="w") as archive,
    ):
        paths = []
        install_root = Path(win_long_path(install))
        for directory, directories, files in os.walk(
            win_long_path(install / "node_modules"),
            followlinks=False,
            onerror=raise_walk_error,
        ):
            links = [
                name
                for name in directories
                if (Path(directory) / name).is_symlink()
                or (Path(directory) / name).is_junction()
            ]
            directories[:] = [
                name for name in directories if name not in links and name != ".bin"
            ]
            paths.extend(Path(directory) / name for name in files + links)
        for path in sorted(paths):
            relative = path.relative_to(install_root).as_posix()
            if (
                relative
                in (
                    "node_modules/.modules.yaml",
                    "node_modules/.pnpm-workspace-state-v1.json",
                    "node_modules/.pnpm/lock.yaml",
                )
                or "/.bin/" in relative
                or path.name == ".bin"
                or path.suffix in (".node", ".exe")
                or "/@esbuild/win32-" in relative
                or "/@esbuild/darwin-" in relative
                or relative.startswith(("node_modules/typescript/", "node_modules/@typescript/", "node_modules/@types/"))
                or relative in ("node_modules/typescript", "node_modules/@typescript", "node_modules/@types")
                or relative.startswith(("node_modules/.pnpm/typescript@", "node_modules/.pnpm/@typescript+", "node_modules/.pnpm/@types+"))
            ):
                continue
            entry = tarfile.TarInfo(relative)
            entry.mtime = 0
            if path.is_symlink() or path.is_junction():
                resolved = path.resolve()
                if not resolved.is_relative_to((install / "node_modules").resolve()):
                    raise ValueError("External runtime dependency link " + relative)
                entry.type = tarfile.SYMTYPE
                entry.linkname = os.path.relpath(resolved, path.parent).replace(
                    "\\", "/"
                )
                entry.mode = 0o777
                archive.addfile(entry)
            elif path.is_file():
                entry.size = path.stat().st_size
                entry.mode = 0o755 if path.read_bytes()[:4] == b"\x7fELF" else 0o644
                with path.open("rb") as stream:
                    archive.addfile(entry, stream)
    temporary.replace(target)
    result = record(target)
    write_json(receipt, result)
    return result


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--pi-source", type=Path, default=Path("C:/external/pi"))
    args = parser.parse_args()
    pin = json.loads((SETUP / "environment.json").read_text())
    setup_inputs = {
        path.relative_to(ROOT).as_posix(): digest(path)
        for path in (
            SETUP / "environment.json",
            SETUP / "acquire_environment.py",
            *(DEPENDENCIES / name for name in DEPENDENCY_FILES),
        )
    }
    revision = pin["durableRevision"]
    pi_source = args.pi_source.resolve()
    if not pi_source.exists():
        pi_source.parent.mkdir(parents=True, exist_ok=True)
        subprocess.run(
            [
                "git",
                "clone",
                "https://github.com/earendil-works/pi.git",
                str(pi_source),
            ],
            check=True,
        )
    subprocess.run(
        ["git", "-C", str(pi_source), "cat-file", "-e", revision + "^{commit}"],
        check=True,
    )
    CACHE.mkdir(parents=True, exist_ok=True)
    token = None

    def registry_headers():
        nonlocal token
        if token is None:
            with urllib.request.urlopen(
                "https://auth.docker.io/token?service=registry.docker.io&scope=repository:library/node:pull",
                timeout=120,
            ) as response:
                token = json.load(response)["token"]
        return {"Authorization": "Bearer " + token}

    architectures = {}
    for abi, architecture in pin["architectures"].items():
        records = {}
        for kind in ("layers", "proot", "guestPackages"):
            records[kind] = []
            for package in architecture[kind]:
                target = ROOT / package["path"]
                if not target.resolve().is_relative_to(CACHE.resolve()):
                    raise ValueError("Dependency path must be under build/dependencies")
                download(
                    package["url"],
                    target,
                    package["sha256"],
                    registry_headers if kind == "layers" else None,
                )
                records[kind].append(package)
        architectures[abi] = dict(
            image=architecture["image"],
            manifestDigest=architecture["manifestDigest"],
            **records,
        )
    source = CACHE / "durable.tar"
    if not source.exists() or digest(source) != pin["durableSource"]["sha256"]:
        temporary = source.with_name(source.name + ".tmp")
        with temporary.open("wb") as output:
            subprocess.run(
                ["git", "-C", str(pi_source), "archive", revision],
                stdout=output,
                check=True,
            )
        if digest(temporary) != pin["durableSource"]["sha256"]:
            raise ValueError("Pi source checksum mismatch")
        temporary.replace(source)
    with tarfile.open(source) as archive:
        catalog_revision = json.load(archive.extractfile("nix/model-catalog.json"))[
            "revision"
        ]
    catalog_hash = catalog_revision.removeprefix("sha256-")
    if (
        not catalog_revision.startswith("sha256-")
        or len(catalog_hash) != 64
        or any(character not in "0123456789abcdef" for character in catalog_hash)
    ):
        raise ValueError("Pinned Pi source has an invalid model catalog revision")
    catalog = CACHE / "models.all.json"
    download(
        "https://pi.dev/api/models/revisions/"
        + catalog_revision
        + "?types=chat,image,classifier",
        catalog,
        catalog_hash,
    )
    dependency_archive = dependencies()
    licenses = []
    for license in pin["licenses"]:
        path = ROOT / license["path"]
        download(license["url"], path, license["sha256"])
        licenses.append(license)
    manifest = {
        "schemaVersion": 1,
        "setupInputs": setup_inputs,
        "durableRevision": revision,
        "durableSource": record(source),
        "durableDependencies": dependency_archive,
        "modelCatalog": record(catalog),
        "licenses": licenses,
        "architectures": architectures,
    }
    write_json(CACHE / "environment.json", manifest)
    print("Dependencies installed under build/dependencies")


if __name__ == "__main__":
    main()
