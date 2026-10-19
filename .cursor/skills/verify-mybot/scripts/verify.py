import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
import uuid
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[4]
APK = ROOT / "androidApp/build/outputs/apk/debug/androidApp-debug.apk"
PACKAGE = "com.zoffl.mybot"
REPORTS = ROOT / "androidApp/build/reports/verify-mybot"


def run(command, **kwargs):
    return subprocess.run(command, check=True, capture_output=True, text=True, encoding="utf-8", timeout=60, **kwargs).stdout.strip()


def select_device(adb):
    devices = []
    for line in run([adb, "devices", "-l"]).splitlines()[1:]:
        fields = line.split()
        if len(fields) < 2 or fields[1] != "device":
            continue
        serial = fields[0]
        command = [adb, "-s", serial]
        name = run(command + ["shell", "getprop", "ro.product.model"])
        if serial.startswith("emulator-"):
            name += " " + run(command + ["emu", "avd", "name"])
        else:
            name += " " + run(command + ["shell", "settings", "get", "global", "device_name"])
        devices.append((serial, name))
    if not devices:
        raise RuntimeError("No running emulator or attached authorized device. No emulator will be started.")
    preferred = [device for device in devices if "personal" in device[1].lower()]
    if len(preferred) == 1:
        return preferred[0]
    if len(devices) == 1:
        return devices[0]
    raise RuntimeError("Several devices are available without a unique name containing 'personal'. Refusing to guess.")


class Instance:
    def __init__(self, directory):
        self.directory = Path(directory).resolve()
        if self.directory.parent != REPORTS.resolve():
            raise RuntimeError("Run directory must be directly inside " + str(REPORTS))
        self.state = json.loads((self.directory / "state.json").read_text(encoding="utf-8"))
        self.adb = [self.state["adb"], "-s", self.state["serial"]]

    def shell(self, *command):
        return run(self.adb + ["shell", *command])

    def save(self):
        (self.directory / "state.json").write_text(json.dumps(self.state, indent=2), encoding="utf-8")

    def pids(self):
        result = subprocess.run(self.adb + ["shell", "pidof", PACKAGE], capture_output=True, text=True, timeout=15)
        return result.stdout.strip()

    def snapshot(self, label):
        remote = self.state["remote_xml"]
        self.shell("uiautomator", "dump", remote)
        source = self.shell("cat", remote)
        (self.directory / (label + ".xml")).write_text(source, encoding="utf-8")
        result = subprocess.run(self.adb + ["exec-out", "screencap", "-p"], check=True, capture_output=True, timeout=20)
        (self.directory / (label + ".png")).write_bytes(result.stdout)
        return ET.fromstring(source)

    def ready(self):
        deadline = time.monotonic() + 90
        while time.monotonic() < deadline:
            tree = self.snapshot("ready")
            deny = next((node for node in tree.iter("node") if node.get("resource-id", "").endswith(":id/permission_deny_button")), None)
            if deny is not None:
                self.tap(deny)
                continue
            texts = [node.get("text") for node in tree.iter("node")]
            if "Session unavailable" in texts:
                raise RuntimeError("Session unavailable; inspect ready.xml")
            if "DeepSeek · Ready" in texts:
                return tree
            time.sleep(1)
        raise RuntimeError("Chat did not become usable; inspect ready.xml")

    def tap(self, node):
        left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
        self.shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))

    def doctor(self):
        if self.state.get("cleaned"):
            raise RuntimeError("This run has been cleaned up")
        path = self.shell("pm", "path", PACKAGE).removeprefix("package:")
        installed = self.shell("sha256sum", path).split()[0]
        expected = hashlib.sha256(APK.read_bytes()).hexdigest()
        app_pid = self.pids()
        rows = [line.split() for line in self.shell("ps", "-A", "-o", "PID,PPID,NAME").splitlines()[1:]]
        children = [row[0] for row in rows if row[1:] == [app_pid, "pi-rpc"]]
        if installed != expected or installed != self.state["apk_hash"] or len(children) != 1:
            raise RuntimeError("Doctor failed: require matching APK and exactly one associated Pi process")
        return {"serial": self.state["serial"], "name": self.state["name"], "apk_hash": installed, "app_pid": app_pid, "pi_pid": children[0]}

    def cleanup(self):
        if self.state.get("cleaned"):
            return
        if not self.state["original_pid"] and self.state.get("launched"):
            current = self.pids()
            if current and current == self.state.get("owned_pid"):
                self.shell("am", "force-stop", PACKAGE)
            elif current:
                raise RuntimeError("App PID changed; refusing to stop an unowned process")
        self.shell("rm", "-f", self.state["remote_xml"])
        self.state["cleaned"] = True
        self.save()
        (self.directory / "cleanup.json").write_text(json.dumps({"evidence_retained": True, "existing_session_preserved": bool(self.state["original_pid"])}), encoding="utf-8")


def launch(adb):
    serial, name = select_device(adb)
    REPORTS.mkdir(parents=True, exist_ok=True)
    directory = REPORTS / uuid.uuid4().hex
    directory.mkdir()
    command = [adb, "-s", serial]
    original = subprocess.run(command + ["shell", "pidof", PACKAGE], capture_output=True, text=True, timeout=15).stdout.strip()
    state = {"adb": adb, "serial": serial, "name": name, "original_pid": original, "apk_hash": hashlib.sha256(APK.read_bytes()).hexdigest(), "remote_xml": "/sdcard/mybot-verify-" + directory.name + ".xml"}
    (directory / "state.json").write_text(json.dumps(state, indent=2), encoding="utf-8")
    instance = Instance(directory)
    try:
        installed_path = instance.shell("pm", "path", PACKAGE)
        installed_hash = instance.shell("sha256sum", installed_path.removeprefix("package:")).split()[0] if installed_path else None
        if installed_hash != state["apk_hash"]:
            if original:
                raise RuntimeError("Running app differs from local build; refusing to replace its session")
            run(command + ["install", "-r", str(APK)])
        instance.state["launched"] = True
        instance.save()
        instance.shell("am", "start", "-n", PACKAGE + "/.MainActivity")
        instance.state["owned_pid"] = instance.pids()
        instance.save()
        instance.ready()
        result = instance.doctor()
        (directory / "launch.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
        print(directory)
    except Exception:
        instance.cleanup()
        raise


def drive(instance, feature):
    before = instance.doctor()
    instance.snapshot(feature + "-before")
    source = ROOT / "tests/pi" / ("verify_" + feature + ".py")
    output = instance.directory / feature
    output.mkdir(exist_ok=True)
    journal = output / "actions.jsonl"
    wrapper = '''import json, runpy, sys, time
from pathlib import Path
journal = Path(sys.argv[1])
target = sys.argv[2]
sys.argv = sys.argv[2:]
def audit(event, args):
    if event == "subprocess.Popen":
        with journal.open("a", encoding="utf-8") as stream:
            stream.write(json.dumps({"time": time.time(), "command": args[1]}) + "\\n")
sys.addaudithook(audit)
runpy.run_path(target, run_name="__main__")
'''
    remote = {"chat": "/sdcard/mybot-verification.xml", "tools": "/sdcard/mybot-tools.xml", "notification": "/sdcard/mybot-notification.xml"}[feature]
    existed = instance.shell("sh", "-c", "'test -e " + remote + " && echo yes || echo no'") == "yes"
    try:
        result = subprocess.run([sys.executable, "-c", wrapper, str(journal), str(source), "--device", instance.state["serial"], "--adb", instance.state["adb"]], capture_output=True, text=True, encoding="utf-8", timeout=300)
        (output / "result.txt").write_text(result.stdout + result.stderr + "\nexit_code=" + str(result.returncode), encoding="utf-8")
        legacy = ROOT / "androidApp/build/reports" / ("pi-" + feature)
        if legacy.exists():
            for path in legacy.iterdir():
                if path.is_file():
                    shutil.copy2(path, output / path.name)
        result.check_returncode()
        tree = instance.snapshot(feature + "-after")
        after = instance.doctor()
        if before["pi_pid"] != after["pi_pid"] and feature != "notification":
            raise RuntimeError("Pi process changed during the journey")
        if feature == "chat":
            tokens = re.findall(r"PI_[A-F0-9]{10}", ET.tostring(tree, encoding="unicode"))
            if not tokens:
                raise RuntimeError("No conversation token in resulting screen")
            token = tokens[-1]
            command = "'find files/pi-sessions -type f -name *.jsonl -exec grep -l " + token + " {} \\;'"
            sessions = instance.shell("run-as", PACKAGE, "sh", "-c", command)
            if not sessions:
                raise RuntimeError("The UI token was not persisted to a session file")
            (output / "session-proof.txt").write_text("token=" + token + "\nmatching_session_files=\n" + sessions, encoding="utf-8")
        (output / "process-proof.json").write_text(json.dumps({"before": before, "after": after}, indent=2), encoding="utf-8")
        print("PASS " + feature + ": " + str(output))
    finally:
        if not existed:
            instance.shell("rm", "-f", remote)


def prompt(instance, text, expected):
    instance.doctor()
    if not re.fullmatch(r"[A-Za-z0-9 .,:/_-]+", text):
        raise RuntimeError("Prompt input supports ASCII letters, numbers, spaces and .,:/_- only")
    tree = instance.ready()
    editor = next(node for node in tree.iter("node") if node.get("class") == "android.widget.EditText")
    if editor.get("text"):
        raise RuntimeError("Composer contains an existing draft; refusing to replace it")
    instance.snapshot("prompt-before")
    instance.tap(editor)
    instance.shell("input", "text", text.replace(" ", "%s"))
    tree = instance.snapshot("prompt-typed")
    if not any(node.get("text") == text for node in tree.iter("node")):
        raise RuntimeError("Typed prompt is not visible")
    instance.tap(next(node for node in tree.iter("node") if node.get("text") == "Send"))
    (instance.directory / "prompt-action.json").write_text(json.dumps({"text": text, "action": "tap Send", "expected": expected}), encoding="utf-8")
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        tree = instance.snapshot("prompt-after")
        texts = [node.get("text", "") for node in tree.iter("node")]
        if "Session unavailable" in texts:
            raise RuntimeError("Session unavailable")
        if "DeepSeek · Ready" in texts and re.search(expected, "\n".join(value for value in texts if value != text)):
            print("PASS prompt: " + str(instance.directory))
            return
        time.sleep(1)
    raise RuntimeError("Expected assistant response did not appear")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["launch", "doctor", "drive", "prompt", "snapshot", "cleanup"])
    parser.add_argument("--run", type=Path)
    parser.add_argument("--feature", choices=["chat", "tools", "notification"], default="chat")
    parser.add_argument("--text")
    parser.add_argument("--expect")
    args = parser.parse_args()
    if args.action == "launch":
        adb = shutil.which("adb")
        if not adb:
            raise RuntimeError("adb must be on PATH")
        launch(adb)
        return
    if not args.run:
        parser.error("--run is required")
    instance = Instance(args.run)
    if args.action == "doctor":
        print(json.dumps(instance.doctor(), indent=2))
    elif args.action == "drive":
        try:
            drive(instance, args.feature)
        except Exception:
            instance.cleanup()
            raise
    elif args.action == "snapshot":
        instance.snapshot("manual-" + uuid.uuid4().hex[:8])
    elif args.action == "prompt":
        if not args.text or not args.expect:
            parser.error("prompt requires --text and --expect")
        try:
            prompt(instance, args.text, args.expect)
        except Exception:
            instance.cleanup()
            raise
    else:
        instance.cleanup()
        print("Cleanup complete; evidence retained at " + str(instance.directory))


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print("ERROR: " + str(error), file=sys.stderr)
        sys.exit(1)
