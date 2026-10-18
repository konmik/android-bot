import argparse
import json
from pathlib import Path, PurePosixPath

from prepare_node import ARCHITECTURES, PREFIX, REPOSITORY, library_name, normalize_elf, package_index, package_payload


COMMANDS = {
    "bin/proot": "libproot_exec.so",
    "libexec/proot/loader": "libproot_loader.so",
    "libexec/proot/loader32": "libproot_loader32.so",
}


def prepare(abi, output):
    packages = package_index(ARCHITECTURES[abi])
    cache = output / "downloads"
    cache.mkdir(parents=True, exist_ok=True)
    native = output / "jniLibs" / abi
    native.mkdir(parents=True, exist_ok=True)
    pending = ["proot"]
    selected = {}
    for_name = {}
    while pending:
        name = pending.pop()
        if name in selected or name == "termux-tools":
            continue
        package = packages[name]
        selected[name] = package
        pending.extend(package.dependencies)
        with package_payload(package, cache) as archive:
            for member in archive.getmembers():
                path = member.name.removeprefix("./").removeprefix(PREFIX)
                if not member.isfile():
                    continue
                if path in COMMANDS or (path.startswith("lib/") and ".so" in path):
                    payload = archive.extractfile(member).read()
                    target = COMMANDS.get(path, library_name(PurePosixPath(path).name))
                    if path not in ("libexec/proot/loader", "libexec/proot/loader32"):
                        payload, _ = normalize_elf(payload)
                    (native / target).write_bytes(payload)
                    for_name[path] = target
                elif path.startswith("share/doc/"):
                    target = output / "assets/runtime/proot/licenses" / path.removeprefix("share/doc/")
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(archive.extractfile(member).read())
    if set(COMMANDS) - for_name.keys():
        raise ValueError("Missing PRoot executable or loaders")
    return [{"name": p.name, "version": p.version, "url": REPOSITORY + p.filename, "sha256": p.sha256} for p in selected.values()]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--abi", choices=ARCHITECTURES, action="append")
    parser.add_argument("--output", type=Path, default=Path(__file__).resolve().parents[2] / "androidApp/build/generated/proot")
    args = parser.parse_args()
    distributions = {abi: prepare(abi, args.output) for abi in args.abi or ARCHITECTURES}
    metadata = args.output / "assets/runtime/proot/distribution.json"
    metadata.write_text(json.dumps(distributions, indent=2) + "\n", encoding="utf-8")
    print("Prepared PRoot for " + ", ".join(distributions))


if __name__ == "__main__":
    main()
