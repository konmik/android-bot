import argparse
import json
import os
import re
import subprocess
import sys
from pathlib import Path


def read_key(env_path):
    for line in env_path.read_text(encoding="utf-8-sig").splitlines():
        match = re.match(r"^\s*(?:export\s+)?MODEL_API_DEV_KEY\s*=\s*(.*)$", line)
        if not match:
            continue
        value = match[1].strip()
        if value.startswith(('"', "'")):
            quote = value[0]
            end = value.find(quote, 1)
            if end < 0 or value[end + 1 :].strip().split(" ", 1)[0] not in ("", "#"):
                raise ValueError("Invalid quoted MODEL_API_DEV_KEY in .env")
            value = value[1:end]
        else:
            value = re.split(r"\s+#", value, maxsplit=1)[0].strip()
        if value:
            return value
    raise ValueError("Set MODEL_API_DEV_KEY in the local .env file")


def prepare(root, build_type, output=None):
    output = output or (
        root
        / "androidApp/build/generated/configuration"
        / build_type
        / "assets/runtime/model.json"
    )
    relative_output = output.resolve().relative_to(root).as_posix()
    tracked = subprocess.run(
        ["git", "ls-files", "--", ".env", "androidApp/build/generated/runtime", relative_output],
        cwd=root,
        capture_output=True,
        text=True,
        check=True,
    )
    if tracked.stdout.strip():
        raise ValueError("The .env file and generated runtime must remain untracked")
    configuration = {"apiKey": read_key(root / ".env")} if build_type == "debug" else {}
    output.parent.mkdir(parents=True, exist_ok=True)
    temporary = output.with_suffix(".tmp")
    temporary.write_text(json.dumps(configuration), encoding="utf-8")
    os.replace(temporary, output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("build_type", choices=("debug", "release"))
    parser.add_argument("--output", type=Path)
    arguments = parser.parse_args()
    try:
        prepare(Path(__file__).resolve().parents[2], arguments.build_type, arguments.output)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(str(error))
