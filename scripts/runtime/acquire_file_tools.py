import gzip
import hashlib
import io
import json
from pathlib import Path
import shlex
import subprocess
import tarfile
import tempfile


ROOT = Path(__file__).resolve().parents[2]
CONTRACT = ROOT / "scripts/runtime/file-tools.json"


def acquire(architectures):
    contract = json.loads(CONTRACT.read_text())
    platforms = json.loads((ROOT / "scripts/runtime/node-image.json").read_text())["platforms"]
    packages = " ".join(shlex.quote(package) for package in contract["packages"])
    commands = " ".join(shlex.quote(command) for command in contract["commands"])
    work = ROOT / "temp/agent-environment"
    work.mkdir(parents=True, exist_ok=True)
    for abi, architecture in architectures.items():
        platform = "amd64" if abi == "x86_64" else "arm64"
        base_layers = [layer for layer in architecture["layers"] if layer.get("purpose") != "file-tools"]
        if architecture["manifestDigest"] != platforms[platform]["digest"]:
            raise ValueError("File tools must use the pinned Node image")
        if len(base_layers) != len(platforms[platform]["manifest"]["layers"]):
            raise ValueError("Unexpected base image layers")
        image = "mybot-file-tools:" + abi
        with tempfile.TemporaryDirectory(prefix="file-tools-", dir=work) as directory:
            directory = Path(directory)
            dockerfile = "FROM node@" + architecture["manifestDigest"] + "\n"
            dockerfile += "RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends " + packages
            dockerfile += " && for command in " + commands + "; do command -v \"$command\" >/dev/null || exit 1; done"
            dockerfile += " && rm -rf /var/lib/apt/lists/*\n"
            (directory / "Dockerfile").write_text(dockerfile)
            subprocess.run(["docker", "build", "--platform", "linux/" + platform, "--tag", image, str(directory)], check=True)
            saved = directory / "image.tar"
            subprocess.run(["docker", "image", "save", "--output", str(saved), image], check=True)
            with tarfile.open(saved) as archive:
                exported = json.load(archive.extractfile("manifest.json"))[0]
                if len(exported["Layers"]) != len(base_layers) + 1:
                    raise ValueError("Expected one installed file tools layer")
                payload = archive.extractfile(exported["Layers"][-1]).read()
                with tarfile.open(fileobj=io.BytesIO(payload)) as layer:
                    status = layer.extractfile("var/lib/dpkg/status").read().decode()
                    for package in contract["packages"]:
                        if not any("Package: " + package + "\n" in entry and "Status: install ok installed\n" in entry for entry in status.split("\n\n")):
                            raise ValueError("File tools package was not installed " + package)
            if not payload.startswith(b"\x1f\x8b"):
                payload = gzip.compress(payload, compresslevel=6, mtime=0)
            sha256 = hashlib.sha256(payload).hexdigest()
            target = ROOT / "vendor/agent-environment/oci" / sha256
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(payload)
            architecture["layers"] = base_layers + [dict(path=target.relative_to(ROOT).as_posix(), sha256=sha256, purpose="file-tools", packages=contract["packages"])]
            print("Pinned file tools for " + abi + " " + sha256)


def main():
    path = ROOT / "scripts/runtime/environment.json"
    manifest = json.loads(path.read_text())
    acquire(manifest["architectures"])
    path.write_text(json.dumps(manifest, indent=2) + "\n")


if __name__ == "__main__":
    main()
