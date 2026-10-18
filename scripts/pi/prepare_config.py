import json
import os
from pathlib import Path
import re
import subprocess
import sys


def read_key(env_path):
    for line in env_path.read_text(encoding="utf-8-sig").splitlines():
        match = re.match(r"^\s*(?:export\s+)?DEEPSEEK_API_DEV_KEY\s*=\s*(.*)$", line)
        if not match:
            continue
        value = match[1].strip()
        if value.startswith(('"', "'")):
            quote = value[0]
            end = value.find(quote, 1)
            if end < 0 or value[end + 1:].strip().split(" ", 1)[0] not in ("", "#"):
                raise ValueError("Invalid quoted DEEPSEEK_API_DEV_KEY in .env")
            value = value[1:end]
        else:
            value = re.split(r"\s+#", value, maxsplit=1)[0].strip()
        if value:
            return value
    raise ValueError("Set DEEPSEEK_API_DEV_KEY in the local .env file")


def prepare(root):
    tracked = subprocess.run(
        ["git", "ls-files", "--", ".env", "androidApp/build/generated/pi-runtime"],
        cwd=root, capture_output=True, text=True, check=True,
    )
    if tracked.stdout.strip():
        raise ValueError("The .env file and generated runtime must remain untracked")
    key = read_key(root / ".env")
    output = root / "androidApp/build/generated/pi-runtime/assets/pi-runtime/deepseek.json"
    output.parent.mkdir(parents=True, exist_ok=True)
    temporary = output.with_suffix(".tmp")
    temporary.write_text(json.dumps({"apiKey": key}), encoding="utf-8")
    os.replace(temporary, output)


if __name__ == "__main__":
    try:
        prepare(Path(__file__).resolve().parents[2])
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(str(error))
