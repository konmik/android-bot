import gzip
import hashlib
import io
import re
import struct
import tarfile
import urllib.request
from dataclasses import dataclass
from pathlib import Path, PurePosixPath


REPOSITORY = "https://packages.termux.dev/apt/termux-main/"
ARCHITECTURES = {"arm64-v8a": "aarch64", "x86_64": "x86_64"}
PREFIX = "data/data/com.termux/files/usr/"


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
