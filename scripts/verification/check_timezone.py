import argparse
import json
from pathlib import Path
import queue
import shlex
import subprocess
import threading
import time
import uuid


parser = argparse.ArgumentParser()
parser.add_argument("--serial", required=True)
parser.add_argument("--package", default="com.zoffl.android.bot")
args = parser.parse_args()
adb = ["adb", "-s", args.serial]


def device(*command):
    return subprocess.check_output(adb + ["shell", *command], text=True).strip()


base = f"/data/user/0/{args.package}"
manifest_path = Path(__file__).resolve().parents[2] / "androidApp/build/generated/environment/assets/runtime/environment/manifest.json"
manifest = json.loads(manifest_path.read_text())
abi = device("getprop", "ro.product.cpu.abi")
root = f"{base}/files/linux/environments/{manifest['environmentId']}-{abi}"
apk = next(line.removeprefix("package:") for line in device("pm", "path", args.package).splitlines() if line.endswith("/base.apk"))
native = str(Path(apk).parent).replace("\\", "/") + "/lib/" + {"x86_64": "x86_64", "arm64-v8a": "arm64"}[abi]
original = device("getprop", "persist.sys.timezone")
assert original, "Android timezone is missing"
command = [
    "/system/bin/env", f"LD_LIBRARY_PATH={native}",
    f"PROOT_LOADER={native}/libproot_loader.so", f"PROOT_TMP_DIR={base}/cache",
    "/system/bin/setsid", f"{native}/libproot_exec.so", "--link2symlink", "-0", "-r", root,
    "-b", "/dev", "-b", "/proc", "-b", "/sys", "-w", "/tmp",
    "/usr/bin/env", "-i", "HOME=/root", "PATH=/usr/local/bin:/usr/bin:/bin",
    "/bin/bash", "--noprofile", "--norc",
]
probe = """
const { readFileSync } = require('node:fs');
const { execFileSync } = require('node:child_process');
const dates = ['2026-01-15T12:00:00Z', '2026-07-15T12:00:00Z'];
console.log(JSON.stringify({
  zone: readFileSync('/etc/timezone', 'utf8').trim(),
  offsets: dates.map(date => execFileSync('date', ['-d', date, '+%z'], {encoding: 'utf8'}).trim()),
  nodeOffsets: dates.map(date => new Date(date).getTimezoneOffset()),
  utc: execFileSync('date', ['-u', '-d', dates[0], '+%z'], {encoding: 'utf8'}).trim(),
  tz: process.env.TZ ?? null,
}));
"""


class Shell:
    def __init__(self):
        self.process = subprocess.Popen(
            adb + ["shell", "-T", "run-as", args.package, "sh", "-c", shlex.quote(shlex.join(command))],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
        )
        self.lines = queue.Queue()
        threading.Thread(target=self.read, daemon=True).start()

    def read(self):
        for line in self.process.stdout:
            self.lines.put(line.rstrip())
        self.lines.put(None)

    def run(self, text):
        marker = "timezone-check-" + uuid.uuid4().hex
        self.process.stdin.write(text + "\nprintf '%s\\n' " + marker + "\n")
        self.process.stdin.flush()
        output = []
        deadline = time.monotonic() + 30
        while True:
            line = self.lines.get(timeout=max(0.01, deadline - time.monotonic()))
            if line == marker:
                return output
            if line is None:
                raise RuntimeError("Linux shell exited: " + "\n".join(output))
            output.append(line)

    def observe(self):
        return json.loads(self.run("node -e " + shlex.quote(probe))[-1])

    def close(self):
        if self.process.poll() is None:
            self.process.stdin.write("exit\n")
            self.process.stdin.flush()
        self.process.wait(timeout=15)


def await_zone(shell, zone):
    deadline = time.monotonic() + 20
    while True:
        observed = shell.observe()
        if observed["zone"] == zone:
            return observed
        if time.monotonic() >= deadline:
            raise AssertionError(f"Android zone {zone}, Linux still {observed}")
        time.sleep(0.1)


shell = Shell()
try:
    initial = shell.observe()
    assert initial["zone"] == original, (original, initial)
    pid = shell.run("echo $$")
    print("PASS startup", json.dumps(initial))
    for zone, offsets, node_offsets in [
        ("Asia/Kathmandu", ["+0545", "+0545"], [-345, -345]),
        ("Europe/Amsterdam", ["+0100", "+0200"], [-60, -120]),
    ]:
        device("cmd", "alarm", "set-timezone", zone)
        observed = await_zone(shell, zone)
        assert observed["offsets"] == offsets, observed
        assert observed["nodeOffsets"] == node_offsets, observed
        assert observed["utc"] == "+0000", observed
        assert observed["tz"] is None, observed
        assert shell.run("echo $$") == pid, "The shell restarted"
        print("PASS running session", json.dumps(observed))
        fresh = Shell()
        try:
            assert fresh.observe() == observed, "New process differs from existing session"
            print("PASS new process", zone)
        finally:
            fresh.close()
finally:
    try:
        device("cmd", "alarm", "set-timezone", original)
        restored = await_zone(shell, original)
        print("PASS restored", json.dumps(restored))
    finally:
        shell.close()
