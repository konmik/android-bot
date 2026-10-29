import argparse
import collections
import hashlib
import io
import json
import msvcrt
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile
import uuid
import zipfile


STUDIO_BUILD = "262.10968.63.2623.16689957"
STRATEGY = Path(__file__).resolve().parents[1]
CONTAINERFILE = STRATEGY / "inspections/Containerfile"


def run(*args, **kwargs):
    return subprocess.run(args, check=True, **kwargs)


def prepare_image(podman, studio, output):
    product = json.loads((studio / "product-info.json").read_text(encoding="utf-8"))
    if product["buildNumber"] != STUDIO_BUILD:
        raise RuntimeError(f"These Qodana plugin adaptations require Android Studio build {STUDIO_BUILD}.")
    digest = hashlib.sha256(CONTAINERFILE.read_bytes() + STUDIO_BUILD.encode()).hexdigest()[:16]
    image = f"localhost/android-quality-qodana-studio:{digest}"
    exists = subprocess.run([podman, "image", "exists", image])
    if exists.returncode == 0:
        return image
    if exists.returncode != 1:
        raise RuntimeError("Cannot query the Podman image store.")
    with tempfile.TemporaryDirectory(dir=output) as directory:
        context = Path(directory)
        shutil.copyfile(CONTAINERFILE, context / "Containerfile")
        for name in ("android", "smali", "gradle-dsl", "compose-ide-plugin", "android-compose-ide-plugin"):
            target = context / name
            shutil.copytree(studio / "plugins" / name, target)
            for jar in (target / "lib").glob("*.jar"):
                with zipfile.ZipFile(jar) as archive:
                    if "META-INF/plugin.xml" not in archive.namelist():
                        continue
                    entries = [(entry, archive.read(entry.filename)) for entry in archive.infolist()]
                with zipfile.ZipFile(jar, "w") as archive:
                    for entry, data in entries:
                        if entry.filename == "META-INF/plugin.xml":
                            data = data.replace(b'until-build="262.10968.63"', b'until-build="262.*"')
                            data = data.replace(b'until-build="262.10968.63.*"', b'until-build="262.*"')
                        archive.writestr(entry, data)
        run(podman, "build", "--tag", image, str(context))
    return image


def transfer_source(podman, image, volume, root, output):
    records = subprocess.check_output(["git", "ls-files", "-sz"], cwd=root).decode().split("\0")
    modes = {}
    for record in filter(None, records):
        metadata, name = record.split("\t", 1)
        modes[name] = int(metadata.split()[0], 8) & 0o777
    names = subprocess.check_output(
        ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"], cwd=root
    ).decode().split("\0")
    with tempfile.TemporaryDirectory(dir=output) as directory:
        bundle = Path(directory) / "source.bundle"
        run("git", "bundle", "create", str(bundle), "HEAD", cwd=root)
        process = subprocess.Popen(
            [podman, "run", "--rm", "-i", "--entrypoint", "/bin/tar",
             "-v", f"{volume}:/data/project", image, "-xf", "-", "-C", "/data/project"],
            stdin=subprocess.PIPE,
        )
        try:
            with tarfile.open(fileobj=process.stdin, mode="w|") as archive:
                for name in filter(None, names):
                    path = root / name
                    if not path.is_file() and not path.is_symlink():
                        continue
                    info = archive.gettarinfo(str(path), arcname=name)
                    info.mode = modes.get(name, 0o644)
                    if info.isfile():
                        with path.open("rb") as source:
                            archive.addfile(info, source)
                    else:
                        archive.addfile(info)
                archive.add(bundle, arcname=".qodana-source.bundle")
                data = b"sdk.dir=/opt/android-sdk\n"
                info = tarfile.TarInfo("local.properties")
                info.size, info.mode = len(data), 0o644
                archive.addfile(info, io.BytesIO(data))
        finally:
            process.stdin.close()
            status = process.wait()
        if status:
            raise RuntimeError("Transferring the current checkout failed.")


def inspect(podman, image, root, output):
    identifier = uuid.uuid4().hex
    cache_key = hashlib.sha256(str(root).encode()).hexdigest()[:12]
    container = f"android-quality-inspections-{identifier}"
    source = f"{container}-source"
    results = f"{container}-results"
    ide = f"{container}-ide"
    report = output / identifier
    run(podman, "volume", "create", source, stdout=subprocess.DEVNULL)
    try:
        transfer_source(podman, image, source, root, output)
        command = (
            "git -C /data/project init -q && "
            "git -C /data/project config core.autocrlf true && "
            "git -C /data/project fetch -q .qodana-source.bundle HEAD && "
            "git -C /data/project reset -q --mixed FETCH_HEAD && "
            "rm /data/project/.qodana-source.bundle && "
            "exec /opt/idea/bin/qodana --config android-app-strategy/inspections/qodana.yaml"
        )
        scan = subprocess.run([
            podman, "run", "--name", container, "--memory", "7g", "--cpus", "4",
            "--entrypoint", "/bin/bash", "-v", f"{source}:/data/project",
            "-v", f"android-quality-inspections-{cache_key}-cache:/data/cache",
            "-v", f"{ide}:/data/cache/idea",
            "-v", f"android-quality-inspections-{cache_key}-sdk:/opt/android-sdk",
            "-v", f"{results}:/data/results", image, "-lc", command,
        ])
        report.mkdir()
        run(podman, "cp", f"{container}:/data/results/.", str(report))
        print(f"Inspection report: {report}", flush=True)
        if scan.returncode:
            return scan.returncode
        sarif = json.loads((report / "qodana.sarif.json").read_text(encoding="utf-8"))
        analyses = sarif.get("runs")
        if not isinstance(analyses, list) or not analyses:
            raise RuntimeError("Qodana returned no analysis runs.")
        counts = collections.Counter()
        for analysis in analyses:
            if not analysis.get("invocations") or any(
                not invocation.get("executionSuccessful", False) for invocation in analysis["invocations"]
            ):
                raise RuntimeError("Qodana did not complete the inspections successfully.")
            for result in analysis.get("results", []):
                level = result.get("level", "warning")
                counts[level] += 1
                if level == "error":
                    location = result["locations"][0]["physicalLocation"]
                    print(f"{location['artifactLocation']['uri']}:{location['region']['startLine']}: "
                          f"{result['message']['text']}", flush=True)
        print(f"Inspections: {counts['error']} errors, {counts['warning']} warnings, {counts['note']} notes.")
        return 1 if counts["error"] else 0
    finally:
        subprocess.run([podman, "rm", "--force", container], stdout=subprocess.DEVNULL)
        subprocess.run([podman, "volume", "rm", "--force", source, results, ide], stdout=subprocess.DEVNULL)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--podman", default="podman")
    parser.add_argument("--root", type=Path, default=Path.cwd())
    parser.add_argument("--studio", type=Path, default=Path(
        os.environ.get("ANDROID_STUDIO_HOME", "C:/Program Files/Android/Android Studio")
    ))
    args = parser.parse_args()
    root = args.root.resolve()
    output = root / ".qodana/inspections"
    output.mkdir(parents=True, exist_ok=True)
    with (output / "run.lock").open("a+b") as lock:
        if lock.tell() == 0:
            lock.write(b"0")
            lock.flush()
        lock.seek(0)
        try:
            msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
        except OSError as error:
            raise RuntimeError("Inspections are already running for this checkout.") from error
        try:
            return inspect(args.podman, prepare_image(args.podman, args.studio, output), root, output)
        finally:
            lock.seek(0)
            msvcrt.locking(lock.fileno(), msvcrt.LK_UNLCK, 1)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError, subprocess.CalledProcessError) as error:
        print(f"Inspection check failed: {error}", file=sys.stderr)
        sys.exit(1)
