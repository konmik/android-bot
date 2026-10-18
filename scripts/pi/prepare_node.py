import argparse
import gzip
import hashlib
import io
import json
import re
import struct
import tarfile
import urllib.request
from dataclasses import dataclass
from pathlib import Path, PurePosixPath


REPOSITORY = "https://packages.termux.dev/apt/termux-main/"
ARCHITECTURES = {"arm64-v8a": "aarch64", "x86_64": "x86_64"}
PREFIX = "data/data/com.termux/files/usr/"
COMMANDS = {"bin/node": "libnode_exec.so", "bin/bash": "libbash_exec.so"}
PACKAGES = ("nodejs", "bash")


@dataclass(frozen=True)
class Package:
    name: str
    version: str
    filename: str
    sha256: str
    dependencies: tuple[str, ...]


def package_index(architecture):
    url = f"{REPOSITORY}dists/stable/main/binary-{architecture}/Packages.gz"
    source = gzip.decompress(urllib.request.urlopen(url, timeout=120).read()).decode()
    packages = {}
    for paragraph in source.split("\n\n"):
        fields = {}
        for line in paragraph.splitlines():
            if line and not line[0].isspace() and ": " in line:
                key, value = line.split(": ", 1)
                fields[key] = value
        if "Package" not in fields:
            continue
        dependencies = tuple(
            re.split(r"[\s(:]", dependency.strip())[0]
            for dependency in fields.get("Depends", "").split(",")
            if dependency.strip()
        )
        package = Package(fields["Package"], fields["Version"], fields["Filename"], fields["SHA256"], dependencies)
        packages[package.name] = package
    return packages


def package_payload(package, cache):
    archive = cache / PurePosixPath(package.filename).name.replace(":", "_")
    if not archive.exists() or hashlib.sha256(archive.read_bytes()).hexdigest() != package.sha256:
        payload = urllib.request.urlopen(REPOSITORY + package.filename, timeout=120).read()
        if hashlib.sha256(payload).hexdigest() != package.sha256:
            raise ValueError(f"SHA256 mismatch for {package.name}")
        archive.write_bytes(payload)
    payload = archive.read_bytes()
    if payload[:8] != b"!<arch>\n":
        raise ValueError(f"Invalid Debian archive for {package.name}")
    offset = 8
    while offset + 60 <= len(payload):
        header = payload[offset:offset + 60]
        name = header[:16].decode().strip().rstrip("/")
        length = int(header[48:58])
        offset += 60
        if name.startswith("data.tar"):
            return tarfile.open(fileobj=io.BytesIO(payload[offset:offset + length]), mode="r:*")
        offset += length + length % 2
    raise ValueError(f"Missing data archive for {package.name}")


def library_name(name):
    return re.sub(r"\.so(?:\..*)?$", ".so", name)


def normalize_elf(payload):
    result = bytearray(payload)
    if result[:6] != b"\x7fELF\x02\x01":
        raise ValueError("Expected a little-endian 64-bit ELF binary")
    program_offset = struct.unpack_from("<Q", result, 32)[0]
    entry_size, entry_count = struct.unpack_from("<HH", result, 54)
    segments = [struct.unpack_from("<IIQQQQQQ", result, program_offset + i * entry_size) for i in range(entry_count)]
    dynamic = next(segment for segment in segments if segment[0] == 2)
    entries = [struct.unpack_from("<qQ", result, i) for i in range(dynamic[2], dynamic[2] + dynamic[5], 16)]
    string_address = next(value for tag, value in entries if tag == 5)
    segment = next(segment for segment in segments if segment[0] == 1 and segment[3] <= string_address < segment[3] + segment[5])
    string_offset = segment[2] + string_address - segment[3]
    needed = []
    for tag, value in entries:
        if tag not in (1, 14):
            continue
        start = string_offset + value
        end = result.index(0, start)
        original = result[start:end].decode()
        replacement = library_name(original)
        result[start:end] = replacement.encode().ljust(end - start, b"\0")
        if tag == 1:
            needed.append(replacement)
    return bytes(result), needed


def prepare_architecture(abi, output, cache):
    packages = package_index(ARCHITECTURES[abi])
    pending = list(PACKAGES)
    selected = {}
    files = {}
    links = {}
    while pending:
        name = pending.pop()
        if name in selected:
            continue
        package = packages[name]
        selected[name] = package
        pending.extend(dependency for dependency in package.dependencies if dependency != "termux-tools")
        with package_payload(package, cache) as archive:
            for member in archive.getmembers():
                path = member.name.removeprefix("./")
                if not path.startswith(PREFIX):
                    continue
                relative = path[len(PREFIX):]
                if member.isfile():
                    license_file = relative.startswith("share/doc/") and re.search(r"copyright|license|copying", PurePosixPath(relative).name, re.IGNORECASE)
                    if relative in COMMANDS or re.match(r"lib/[^/]+\.so(?:\..*)?$", relative) or license_file or relative == "etc/tls/cert.pem":
                        files[relative] = archive.extractfile(member).read()
                elif member.issym() or member.islnk():
                    links[relative] = member.linkname
    native = output / "jniLibs" / abi
    native.mkdir(parents=True, exist_ok=True)
    assets = output / "assets" / "pi-runtime" / "node"
    assets.mkdir(parents=True, exist_ok=True)
    libraries = {}
    for path, payload in files.items():
        if path in COMMANDS or path.startswith("lib/"):
            name = COMMANDS.get(path, library_name(PurePosixPath(path).name))
            libraries[name] = normalize_elf(payload)
        elif path.startswith("share/doc/"):
            destination = assets / "licenses" / path[len("share/doc/"):]
            destination.parent.mkdir(parents=True, exist_ok=True)
            destination.write_bytes(payload)
        elif path == "etc/tls/cert.pem":
            (assets / "cert.pem").write_bytes(payload)
    for path, target in links.items():
        if path.startswith("lib/") and re.match(r"lib/[^/]+\.so(?:\..*)?$", path):
            alias = library_name(PurePosixPath(path).name)
            target_name = library_name(PurePosixPath(target).name)
            if alias not in libraries and target_name in libraries:
                libraries[alias] = libraries[target_name]
    system = {"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so"}
    missing_commands = set(COMMANDS.values()) - libraries.keys()
    if missing_commands:
        raise ValueError(f"Missing runtime commands: {sorted(missing_commands)}")
    for name, (_, needed) in libraries.items():
        missing = set(needed) - libraries.keys() - system
        if missing:
            raise ValueError(f"Missing dependencies for {name}: {sorted(missing)}")
    for old in native.glob("*.so"):
        old.unlink()
    for name, (payload, _) in libraries.items():
        destination = native / name
        destination.write_bytes(payload)
        destination.chmod(0o755)
    return {
        "version": selected["nodejs"].version,
        "bashVersion": selected["bash"].version,
        "architecture": ARCHITECTURES[abi],
        "packages": [
            {"name": package.name, "version": package.version, "url": REPOSITORY + package.filename, "sha256": package.sha256}
            for package in sorted(selected.values(), key=lambda package: package.name)
        ],
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path, default=Path(__file__).resolve().parents[2] / "androidApp/build/generated/pi-runtime")
    parser.add_argument("--abi", choices=ARCHITECTURES, action="append")
    args = parser.parse_args()
    cache = args.output / "downloads" / "node"
    cache.mkdir(parents=True, exist_ok=True)
    distributions = {}
    for abi in args.abi or ARCHITECTURES:
        distributions[abi] = prepare_architecture(abi, args.output, cache)
        print(f"Prepared Android Node {distributions[abi]['version']} and Bash {distributions[abi]['bashVersion']} for {abi}")
    metadata = args.output / "assets/pi-runtime/node/distribution.json"
    metadata.write_text(json.dumps({"repository": REPOSITORY, "distributions": distributions}, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
