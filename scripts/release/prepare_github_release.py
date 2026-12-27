import argparse
import hashlib
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
APP_GRADLE = ROOT / "androidApp" / "build.gradle.kts"
RELEASE_APK = ROOT / "androidApp" / "build" / "outputs" / "apk" / "release" / "androidApp-release.apk"
ABIS = ("arm64-v8a", "x86_64")
ARTIFACT_PREFIX = "ultimate-android-bot"


def read_version() -> tuple[str, int]:
    text = APP_GRADLE.read_text(encoding="utf-8")
    name_match = re.search(r'versionName\s*=\s*"([^"]+)"', text)
    code_match = re.search(r"versionCode\s*=\s*(\d+)", text)
    if not name_match or not code_match:
        raise ValueError("Could not read versionName and versionCode from androidApp/build.gradle.kts")
    return name_match.group(1), int(code_match.group(1))


def gradle_executable() -> str:
    return str(ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew"))


def find_apksigner() -> str | None:
    direct = shutil.which("apksigner") or shutil.which("apksigner.bat")
    if direct:
        return direct
    local_props = ROOT / "local.properties"
    if not local_props.is_file():
        return None
    match = re.search(r"^sdk\.dir=(.+)$", local_props.read_text(encoding="utf-8"), re.MULTILINE)
    if not match:
        return None
    sdk_dir = Path(match.group(1).strip().replace("\\:", ":").replace("\\\\", "\\"))
    build_tools = sdk_dir / "build-tools"
    if not build_tools.is_dir():
        return None
    binary = "apksigner.bat" if os.name == "nt" else "apksigner"
    candidates = sorted(build_tools.glob(f"*/{binary}"), reverse=True)
    return str(candidates[0]) if candidates else None


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def verify_apk(apk_path: Path, abi: str, apksigner: str | None) -> None:
    other_abi = "x86_64" if abi == "arm64-v8a" else "arm64-v8a"
    with zipfile.ZipFile(apk_path) as archive:
        names = set(archive.namelist())
    native_abis = {n.split("/")[1] for n in names if n.startswith("lib/") and n.endswith(".so")}
    if native_abis != {abi}:
        raise RuntimeError(f"{apk_path.name} has native ABIs {sorted(native_abis)}, expected [{abi}]")
    required_assets = {
        "assets/runtime/environment/manifest.json",
        f"assets/runtime/environment/{abi}.zip",
        f"assets/runtime/environment/{abi}-entries.json",
        "assets/search-providers.json",
    }
    missing = sorted(required_assets - names)
    if missing:
        raise RuntimeError(f"{apk_path.name} is missing required assets: {missing}")
    if f"assets/runtime/environment/{other_abi}.zip" in names:
        raise RuntimeError(f"{apk_path.name} unexpectedly includes {other_abi}.zip")
    if apksigner:
        subprocess.run([apksigner, "verify", str(apk_path)], check=True)
    elif not any(n.startswith("META-INF/") and n.endswith(".SF") for n in names):
        raise RuntimeError(f"{apk_path.name} does not appear to be signed")


def build_abi_apk(abi: str, output_dir: Path, version_name: str, apksigner: str | None) -> Path:
    command = [
        gradle_executable(),
        ":androidApp:assembleRelease",
        f"-PgithubReleaseAbi={abi}",
    ]
    subprocess.run(command, cwd=ROOT, check=True)
    if not RELEASE_APK.is_file():
        raise FileNotFoundError(
            f"Signed release APK was not created at {RELEASE_APK}. "
            "Check that releaseKeystoreFile and releaseKeystorePasswordFile are configured."
        )
    target = output_dir / f"{ARTIFACT_PREFIX}-v{version_name}-{abi}.apk"
    shutil.copy2(RELEASE_APK, target)
    verify_apk(target, abi, apksigner)
    return target


def write_checksums(artifacts: list[Path], output_dir: Path) -> tuple[Path, dict[str, str]]:
    hashes: dict[str, str] = {}
    lines: list[str] = []
    for artifact in artifacts:
        digest = sha256_file(artifact)
        hashes[artifact.name] = digest
        lines.append(f"{digest}  {artifact.name}")
    checksums_path = output_dir / "SHA256SUMS.txt"
    checksums_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return checksums_path, hashes


def write_release_notes(
    output_dir: Path,
    version_name: str,
    version_code: int,
    artifacts: list[Path],
    hashes: dict[str, str],
) -> Path:
    mb = 1024 * 1024
    rows = []
    for artifact in artifacts:
        abi = "arm64-v8a (most Android phones)" if "arm64-v8a" in artifact.name else "x86_64 (emulators and x86 devices)"
        size_mb = artifact.stat().st_size / mb
        rows.append(f"| `{artifact.name}` | {abi} | {size_mb:.1f} MB | `{hashes[artifact.name]}` |")
    notes = "\n".join(
        [
            f"# Ultimate Android Bot v{version_name}",
            "",
            f"Version code: {version_code}",
            "",
            "## Downloads",
            "",
            "Download the `arm64-v8a` APK for most Android phones.",
            "",
            "| File | Architecture | Size | SHA-256 |",
            "| --- | --- | --- | --- |",
            *rows,
            "",
            "Verify downloads against `SHA256SUMS.txt`.",
            "",
        ]
    )
    notes_path = output_dir / "RELEASE_NOTES.md"
    notes_path.write_text(notes, encoding="utf-8")
    return notes_path


def main() -> None:
    parser = argparse.ArgumentParser(description="Build and verify split signed APKs for GitHub Releases.")
    parser.add_argument("--output", type=Path, help="Output directory (defaults to build/github-release/v<version>).")
    parser.add_argument("--abi", action="append", choices=ABIS, help="Build only the specified ABI (repeatable).")
    args = parser.parse_args()

    version_name, version_code = read_version()
    selected_abis = tuple(args.abi) if args.abi else ABIS
    output_dir = (args.output or (ROOT / "build" / "github-release" / f"v{version_name}")).resolve()
    output_dir.mkdir(parents=True, exist_ok=True)
    apksigner = find_apksigner()

    artifacts = [build_abi_apk(abi, output_dir, version_name, apksigner) for abi in selected_abis]
    checksums_path, hashes = write_checksums(artifacts, output_dir)
    notes_path = write_release_notes(output_dir, version_name, version_code, artifacts, hashes)

    mb = 1024 * 1024
    print(f"\nPrepared GitHub release v{version_name} (versionCode {version_code}) in {output_dir}:")
    for artifact in artifacts:
        print(f"  {artifact.name}: {artifact.stat().st_size / mb:.1f} MB")
    print(f"  {checksums_path.name}")
    print(f"  {notes_path.name}")
    upload_files = " ".join(f'"{p}"' for p in [*artifacts, checksums_path])
    print("\nPublish command:")
    print(f'  gh release create "v{version_name}" {upload_files} --title "v{version_name}" --notes-file "{notes_path}"')


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, RuntimeError, subprocess.CalledProcessError) as error:
        sys.exit(str(error))
