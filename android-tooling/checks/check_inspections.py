import argparse
import collections
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import ctypes
from ctypes import wintypes
import hashlib
import io
import json
import os
import platform
from pathlib import Path
import shlex
import shutil
import subprocess
import sys
import tarfile
import tempfile
from types import MappingProxyType
import urllib.request
import uuid
import zipfile

from source_scope import is_test_source, parse_scope


STUDIO_BUILD = "262.10968.63.2623.16689957"
SCAN_TIMEOUT_SECONDS = 900
STRATEGY = Path(__file__).resolve().parents[1]
CONTAINERFILE = STRATEGY / "inspections/Containerfile"
PODMAN_VERSION = "6.1.4"
PODMAN_ARCHIVES = MappingProxyType({
    "amd64": "8b70cd2511bfac9b65e58858d8fe54eeb68e3420eeb600e3f869b9a4b8576572",
    "arm64": "7987844d58b8d0320de94260d5b3cb414ef7f92db93986f6819f7e36fac125d6",
})


def run(*args, **kwargs):
    return subprocess.run(args, check=True, **kwargs)


def acquire_podman(override, cache):
    if override:
        executable = override
    else:
        architecture = {"amd64": "amd64", "x86_64": "amd64", "arm64": "arm64", "aarch64": "arm64"}.get(platform.machine().lower())
        if architecture is None:
            raise RuntimeError(f"Podman acquisition does not support Windows architecture {platform.machine()}.")
        installation = cache / f"podman-{PODMAN_VERSION}-{architecture}"
        executable = str(installation / "usr/bin/podman.exe")
        if not Path(executable).is_file():
            cache.mkdir(parents=True, exist_ok=True)
            with tempfile.TemporaryDirectory(dir=cache) as directory:
                temporary = Path(directory)
                archive = temporary / "podman.zip"
                url = (f"https://github.com/podman-container-tools/podman/releases/download/v{PODMAN_VERSION}/"
                       f"podman-remote-release-windows_{architecture}.zip")
                print(f"Downloading Podman {PODMAN_VERSION} for Windows {architecture}.", flush=True)
                with urllib.request.urlopen(url, timeout=60) as response, archive.open("wb") as destination:
                    shutil.copyfileobj(response, destination)
                with archive.open("rb") as source:
                    digest = hashlib.file_digest(source, "sha256").hexdigest()
                if digest != PODMAN_ARCHIVES[architecture]:
                    raise RuntimeError("The downloaded Podman archive does not match its pinned SHA-256 checksum.")
                with zipfile.ZipFile(archive) as package:
                    package.extractall(temporary / "unpacked")
                extracted = temporary / "unpacked" / f"podman-{PODMAN_VERSION}"
                if not (extracted / "usr/bin/podman.exe").is_file():
                    raise RuntimeError("The Podman archive does not contain the expected executable.")
                extracted.rename(installation)
    version = run(executable, "--version", capture_output=True, text=True, stdin=subprocess.DEVNULL).stdout.strip()
    components = version.removeprefix("podman version ").split(".")
    if not version.startswith("podman version ") or not components[0].isdigit() or int(components[0]) < 6:
        raise RuntimeError(f"Inspections require Podman 6 or newer. Selected executable reports {version!r}.")
    return executable


@contextmanager
def podman_machine_lock():
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    kernel.CreateMutexW.argtypes = (ctypes.c_void_p, wintypes.BOOL, wintypes.LPCWSTR)
    kernel.CreateMutexW.restype = wintypes.HANDLE
    kernel.WaitForSingleObject.argtypes = (wintypes.HANDLE, wintypes.DWORD)
    kernel.WaitForSingleObject.restype = wintypes.DWORD
    kernel.ReleaseMutex.argtypes = (wintypes.HANDLE,)
    kernel.ReleaseMutex.restype = wintypes.BOOL
    kernel.CloseHandle.argtypes = (wintypes.HANDLE,)
    kernel.CloseHandle.restype = wintypes.BOOL
    handle = kernel.CreateMutexW(None, False, "Local\\AndroidQualityInspectionsPodman")
    if not handle:
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        acquired = kernel.WaitForSingleObject(handle, 0xFFFFFFFF)
        if acquired == 0xFFFFFFFF:
            raise ctypes.WinError(ctypes.get_last_error())
        if acquired not in (0, 0x80):
            raise RuntimeError("Could not acquire ownership of the inspection VM.")
        try:
            yield
        finally:
            if not kernel.ReleaseMutex(handle):
                raise ctypes.WinError(ctypes.get_last_error())
    finally:
        kernel.CloseHandle(handle)


def setup_host(podman):
    run(podman, "system", "hyperv-prep", "--mounts", "3", stdin=subprocess.DEVNULL)
    print("Host setup is complete. Sign out and sign back in to activate new group permissions.", flush=True)


def remove_stale_podman_socket(machine):
    socket = machine.get("ConnectionInfo", {}).get("PodmanSocket", {}).get("Path")
    if socket:
        Path(socket).unlink(missing_ok=True)


def prepare_podman(executable):
    command = (executable, "--connection", "qodana")
    probe = (*command, "info", "--format", "json")
    if subprocess.run(probe, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0:
        return command
    machines = json.loads(run(executable, "machine", "list", "--format", "json",
                              stdout=subprocess.PIPE, text=True, stdin=subprocess.DEVNULL).stdout)
    if not any(machine["Name"] == "qodana" for machine in machines):
        run(executable, "machine", "init", "--provider", "hyperv", "--cpus", "16", "--memory", "24576",
            "--disk-size", "80", "--rootful=false", "--update-connection=false", "qodana", stdin=subprocess.DEVNULL)
    machine = json.loads(run(executable, "machine", "inspect", "qodana",
                             stdout=subprocess.PIPE, text=True, stdin=subprocess.DEVNULL).stdout)[0]
    if machine["State"] == "running":
        run(executable, "machine", "stop", "qodana", stdin=subprocess.DEVNULL)
    elif machine["State"] != "stopped":
        raise RuntimeError(f"Inspection VM qodana is {machine['State']}. Wait for its current operation to finish.")
    remove_stale_podman_socket(machine)
    run(executable, "machine", "start", "--update-connection=false", "qodana", stdin=subprocess.DEVNULL)
    run(*probe, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL)
    return command


def prepare_image(podman, studio, output):
    digest = hashlib.sha256(CONTAINERFILE.read_bytes() + STUDIO_BUILD.encode()).hexdigest()[:16]
    image = f"localhost/android-quality-qodana-studio:{digest}"
    exists = subprocess.run([*podman, "image", "exists", image])
    if exists.returncode == 0:
        return image
    if exists.returncode != 1:
        raise RuntimeError("Cannot query the Podman image store.")
    product = json.loads((studio / "product-info.json").read_text(encoding="utf-8"))
    if product["buildNumber"] != STUDIO_BUILD:
        raise RuntimeError(f"These Qodana plugin adaptations require Android Studio build {STUDIO_BUILD}.")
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
        run(*podman, "build", "--tag", image, str(context))
    return image


def transfer_source(podman, image, volume, root, output, *, include_tests):
    records = subprocess.check_output(["git", "ls-files", "-sz"], cwd=root).decode().split("\0")
    modes = {}
    for record in filter(None, records):
        metadata, name = record.split("\t", 1)
        modes[name] = int(metadata.split()[0], 8) & 0o777
    names = subprocess.check_output(
        ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"], cwd=root
    ).decode().split("\0")
    included = []
    for name in filter(None, names):
        relative = Path(name)
        if not include_tests and is_test_source(relative):
            continue
        path = root / relative
        if not path.is_file() and not path.is_symlink():
            continue
        included.append((name, path))
    manifest_data = "\n".join(name for name, _ in included).encode("utf-8") + b"\n"
    sync_script = (
        "set -e; "
        "tar -xf - -C /data/project; "
        "if [ -f /data/project/.qodana-manifest.prev ]; then "
        "  comm -23 <(sort /data/project/.qodana-manifest.prev) <(sort /data/project/.qodana-manifest) | "
        "  while IFS= read -r stale; do [ -n \"$stale\" ] && rm -f \"/data/project/$stale\"; done; "
        "fi; "
        "mv /data/project/.qodana-manifest /data/project/.qodana-manifest.prev"
    )
    process = subprocess.Popen(
        [*podman, "run", "--rm", "-i", "--entrypoint", "/bin/bash",
         "-v", f"{volume}:/data/project", image, "-lc", sync_script],
        stdin=subprocess.PIPE,
    )
    try:
        with tarfile.open(fileobj=process.stdin, mode="w|") as archive:
            for name, path in included:
                info = archive.gettarinfo(str(path), arcname=name)
                info.mode = modes.get(name, 0o644)
                if info.isfile():
                    with path.open("rb") as source:
                        archive.addfile(info, source)
                else:
                    archive.addfile(info)
            data = b"sdk.dir=/opt/android-sdk\n"
            info = tarfile.TarInfo("local.properties")
            info.size, info.mode = len(data), 0o644
            archive.addfile(info, io.BytesIO(data))
            minfo = tarfile.TarInfo(".qodana-manifest")
            minfo.size, minfo.mode = len(manifest_data), 0o644
            archive.addfile(minfo, io.BytesIO(manifest_data))
    finally:
        process.stdin.close()
        status = process.wait()
    if status:
        raise RuntimeError("Transferring the current checkout failed.")


def format_finding(result, level):
    locations = result.get("locations") or []
    location = locations[0].get("physicalLocation", {}) if locations else {}
    uri = location.get("artifactLocation", {}).get("uri", "<unknown>")
    line = location.get("region", {}).get("startLine")
    place = f"{uri}:{line}" if line is not None else uri
    rule = result.get("ruleId")
    tag = f"[{rule}] ({level})" if rule else f"({level})"
    return f"{place}: {tag} {result.get('message', {}).get('text', '')}"


def inspect(podman, image, root, output, cache_key, module, *, include_tests):
    config = "qodana.yaml" if include_tests else "qodana-unused.yaml"
    pass_name = "all" if include_tests else "main"
    identifier = uuid.uuid4().hex
    container = f"android-quality-inspections-{identifier}"
    source = f"android-quality-inspections-{cache_key}-{pass_name}-project"
    results = f"{container}-results"
    ide = f"{container}-ide"
    report = output / identifier
    run(*podman, "volume", "create", "--ignore", source, stdout=subprocess.DEVNULL)
    try:
        transfer_source(podman, image, source, root, output, include_tests=include_tests)
        command = (
            "rm -rf /data/project/.idea && "
            "if [ ! -d /data/project/.git ]; then git -C /data/project init -q; fi && "
            f"exec /opt/idea/bin/qodana --config android-tooling/inspections/{config}"
        )
        if module is not None:
            command += f" --only-directory {shlex.quote(module)}"
        if not include_tests:
            command += (
                " --property=ide.unused.symbol.calculation.maxFilesToSearchUsagesIn=1000"
                " --property=ide.unused.symbol.calculation.maxFilesSizeToSearchUsagesIn=16777216"
            )
        try:
            scan = subprocess.run([
                *podman, "run", "--name", container, "--memory", "10g", "--cpus", "8",
                "--entrypoint", "/bin/bash", "-v", f"{source}:/data/project",
                "-v", f"android-quality-inspections-{cache_key}-{pass_name}-cache:/data/cache",
                "-v", f"{ide}:/data/cache/idea",
                "-v", f"android-quality-inspections-{cache_key}-sdk:/opt/android-sdk",
                "-v", f"{results}:/data/results", image, "-lc", command,
            ], timeout=SCAN_TIMEOUT_SECONDS)
        except subprocess.TimeoutExpired as error:
            raise RuntimeError(
                f"Qodana inspection ({config}) timed out after {SCAN_TIMEOUT_SECONDS}s. "
                "A timeout is a failure, not a pass; investigate and fix the cause immediately."
            ) from error
        report.mkdir()
        run(*podman, "cp", f"{container}:/data/results/.", str(report))
        print(f"Inspection report ({config}): {report}", flush=True)
        if scan.returncode:
            return scan.returncode
        sarif = json.loads((report / "qodana.sarif.json").read_text(encoding="utf-8"))
        analyses = sarif.get("runs")
        if not isinstance(analyses, list) or not analyses:
            raise RuntimeError("Qodana returned no analysis runs.")
        counts = collections.Counter()
        reported = []
        for analysis in analyses:
            if not analysis.get("invocations") or any(
                not invocation.get("executionSuccessful", False) for invocation in analysis["invocations"]
            ):
                raise RuntimeError("Qodana did not complete the inspections successfully.")
            findings = analysis.get("results", [])
            sanity = analysis.get("properties", {}).get("qodana.sanity.results", [])
            for result in findings + sanity:
                if result.get("baselineState") == "unchanged":
                    continue
                level = result.get("level", "warning")
                counts[level] += 1
                reported.append(format_finding(result, level))
        for line in reported:
            print(line, flush=True)
        print(f"Inspections ({config}): {counts['error']} errors, {counts['warning']} warnings, {counts['note']} notes.", flush=True)
        return 1 if sum(counts.values()) else 0
    finally:
        subprocess.run([*podman, "rm", "--force", container], stdout=subprocess.DEVNULL)
        subprocess.run([*podman, "volume", "rm", "--force", results, ide], stdout=subprocess.DEVNULL)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--podman", help="Use an installed Podman 6 or newer executable instead of the pinned download.")
    parser.add_argument("--setup-host", action="store_true", help="Configure Hyper-V permissions once from an administrator terminal.")
    parser.add_argument("--studio", type=Path, default=Path(
        os.environ.get("ANDROID_STUDIO_HOME", "C:/Program Files/Android/Android Studio")
    ))
    args = parse_scope(parser)
    root = args.root.resolve()
    cache_key = hashlib.sha256(f"{root}\0{args.module or ''}".encode()).hexdigest()[:12]
    output = root / ".qodana/inspections"
    output.mkdir(parents=True, exist_ok=True)
    if args.setup_host and not ctypes.windll.shell32.IsUserAnAdmin():
        raise RuntimeError("Run python android-tooling/checks/check_inspections.py --setup-host "
                           "once from an administrator PowerShell, then sign out and sign back in.")
    executable = acquire_podman(args.podman, root / ".qodana/tools")
    with podman_machine_lock():
        if args.setup_host:
            setup_host(executable)
            return 0
        podman = prepare_podman(executable)
        image = prepare_image(podman, args.studio, output)
        with ThreadPoolExecutor(max_workers=2) as executor:
            first = executor.submit(inspect, podman, image, root, output, cache_key, args.module, include_tests=True)
            second = executor.submit(inspect, podman, image, root, output, cache_key, args.module, include_tests=False)
            status = first.result()
            unused_status = second.result()
        return status or unused_status


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError, subprocess.CalledProcessError) as error:
        print(f"Inspection check failed: {error}", file=sys.stderr)
        sys.exit(1)
