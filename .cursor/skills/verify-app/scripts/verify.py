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
REPORTS = ROOT / "androidApp/build/reports/verify-app"


def app_label():
    resources = ET.parse(ROOT / "androidApp/src/main/res/values/strings.xml")
    return resources.find("string[@name='app_name']").text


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
        if getattr(self, "journal", None):
            with self.journal.open("a", encoding="utf-8") as stream:
                stream.write(json.dumps({"time": time.time(), "command": self.adb + ["shell", *command]}) + "\n")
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
        return self.wait_for(lambda tree: "Ready" in texts(tree), timeout=90)

    def wait_for(self, predicate, timeout=120):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                tree = self.snapshot("ready")
            except (subprocess.CalledProcessError, ET.ParseError):
                time.sleep(1)
                continue
            deny = next((node for node in tree.iter("node") if node.get("resource-id", "").endswith(":id/permission_deny_button")), None)
            if deny is not None:
                self.tap(deny)
                continue
            if "Session unavailable" in texts(tree):
                raise RuntimeError("Session unavailable; inspect ready.xml")
            if predicate(tree):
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
        if installed != expected or installed != self.state["apk_hash"]:
            raise RuntimeError("Doctor failed: require matching APK and exactly one associated agent process")
        return {"serial": self.state["serial"], "name": self.state["name"], "apk_hash": installed, "app_pid": self.pids(), "runtime_pid": self.child_pid()}

    def child_pid(self):
        app_pid = self.pids()
        rows = [line.split() for line in self.shell("ps", "-A", "-o", "PID,PPID,NAME").splitlines()[1:]]
        children = [row[0] for row in rows if row[1:] == [app_pid, "pi-rpc"]]
        if len(children) != 1:
            raise RuntimeError("Expected exactly one associated agent process")
        return children[0]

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
    state = {"adb": adb, "serial": serial, "name": name, "original_pid": original, "apk_hash": hashlib.sha256(APK.read_bytes()).hexdigest(), "remote_xml": "/sdcard/app-verify-" + directory.name + ".xml"}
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


def texts(tree):
    return [node.get("text") for node in tree.iter("node") if node.get("text")]


def retained(instance, process):
    if instance.child_pid() != process:
        raise RuntimeError("The associated agent process changed")


def return_to_chat(instance):
    instance.shell("am", "start", "-n", PACKAGE + "/.MainActivity")
    return instance.ready()


def verify_chat(instance, output):
    process = instance.child_pid()
    token = "CHAT_" + uuid.uuid4().hex[:10].upper()
    prompt(instance, "Reply with only " + token, "(?m)^" + token + "$", label="chat-first")
    prompt(instance, "Repeat the exact token from your previous reply. Reply with only the token.", "(?m)^" + token + "$", label="chat-repeat")
    instance.wait_for(lambda tree: texts(tree).count(token) >= 2)
    retained(instance, process)
    instance.shell("input", "keyevent", "KEYCODE_HOME")
    return_to_chat(instance)
    instance.wait_for(lambda tree: texts(tree).count(token) >= 2)
    retained(instance, process)
    command = "'find files/pi/sessions -type f -name *.jsonl -exec grep -l " + token + " {} \\;'"
    sessions = instance.shell("run-as", PACKAGE, "sh", "-c", command)
    if not sessions:
        raise RuntimeError("The UI token was not persisted to a session file")
    (output / "session-proof.txt").write_text("token=" + token + "\nmatching_session_files=\n" + sessions, encoding="utf-8")


def verify_tools(instance, output):
    token = "TOOLS_" + uuid.uuid4().hex[:8].upper()
    message = (
        "Make exactly two bash tool calls in one assistant message with no text. "
        "The first command is printf HIDDEN_FIRST and the second command is printf HIDDEN_SECOND. "
        "After both finish reply with only " + token
    )
    tree = prompt(instance, message, "(?m)^" + token + "$", label="tools")
    visible = texts(tree)
    if "Tool [2]" not in visible:
        raise RuntimeError("Expected Tool [2]")
    group_index = max(index for index, text in enumerate(visible) if text == "Tool [2]")
    if not visible.index(message) < group_index < visible.index(token):
        raise RuntimeError("Tool group must be between the current prompt and answer")
    if any(value in visible for value in ("HIDDEN_FIRST", "HIDDEN_SECOND", "Tool", "…")):
        raise RuntimeError("Raw tool results or empty assistant bubbles are visible")
    instance.shell("input", "keyevent", "KEYCODE_HOME")
    return_to_chat(instance)
    instance.wait_for(lambda tree: "Tool [2]" in texts(tree) and token in texts(tree))


def verify_notification(instance, output):
    permission = "android.permission.POST_NOTIFICATIONS"
    shell = instance.shell

    def foreground(label, visible=True):
        services = shell("dumpsys", "activity", "services", PACKAGE)
        (output / (label + "-services.txt")).write_text(services, encoding="utf-8")
        if ".SessionService" not in services or "isForeground=true" not in services:
            raise RuntimeError("agent service is not running in the foreground")
        notifications = shell("dumpsys", "notification", "--noredact")
        (output / (label + "-notifications.txt")).write_text(notifications, encoding="utf-8")
        active = notifications.split("Notification List:", 1)[-1].split("Historical Notifications", 1)[0]
        if visible and not re.search(r"NotificationRecord\([^\n]*pkg=com\.zoffl\.mybot\b", active):
            raise RuntimeError("The agent notification is missing")

    def background(process, label, visible=True):
        shell("input", "keyevent", "KEYCODE_HOME")
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            retained(instance, process)
            time.sleep(min(1, max(0, deadline - time.monotonic())))
        foreground(label, visible)
        retained(instance, process)

    permissions = shell("dumpsys", "package", PACKAGE)
    granted = bool(re.search(re.escape(permission) + r": granted=true", permissions))
    settings = [("system", "user_rotation"), ("system", "accelerometer_rotation"), ("global", "always_finish_activities")]
    original = {(scope, key): shell("settings", "get", scope, key) for scope, key in settings}
    try:
        tree = instance.ready()
        editor = next(node for node in tree.iter("node") if node.get("class") == "android.widget.EditText")
        if editor.get("text"):
            raise RuntimeError("Composer contains an existing draft; refusing to replace it")
        shell("pm", "grant", PACKAGE, permission)
        return_to_chat(instance)
        process = instance.child_pid()
        tree = instance.ready()
        editor = next(node for node in tree.iter("node") if node.get("class") == "android.widget.EditText")
        instance.tap(editor)
        draft = "NotificationDraft"
        shell("input", "text", draft)
        instance.snapshot("notification-draft")
        background(process, "home")
        shell("cmd", "statusbar", "expand-notifications")
        tree = instance.wait_for(lambda tree: app_label() in texts(tree), timeout=20)
        instance.snapshot("notification-shade")
        instance.tap(next(node for node in tree.iter("node") if node.get("text") == app_label()))
        tree = instance.ready()
        retained(instance, process)
        editor = next(node for node in tree.iter("node") if node.get("class") == "android.widget.EditText")
        if editor.get("text") != draft:
            raise RuntimeError("Returning from notification lost the unsent draft")
        instance.snapshot("notification-returned")
        instance.tap(editor)
        shell("input", "keyevent", "KEYCODE_MOVE_END")
        shell("input", "keyevent", *(["KEYCODE_DEL"] * len(draft)))
        shell("input", "keyevent", "KEYCODE_BACK")
        shell("settings", "put", "system", "accelerometer_rotation", "0")
        for value in ("1", "0"):
            shell("settings", "put", "system", "user_rotation", value)
            time.sleep(2)
            instance.ready()
            retained(instance, process)
        for cycle in range(3):
            shell("input", "keyevent", "KEYCODE_BACK")
            foreground("back-" + str(cycle))
            return_to_chat(instance)
            retained(instance, process)
            background(process, "cycle-" + str(cycle))
            return_to_chat(instance)
            retained(instance, process)
        shell("settings", "put", "global", "always_finish_activities", "1")
        background(process, "activity-destroyed")
        return_to_chat(instance)
        retained(instance, process)
        finish = original[("global", "always_finish_activities")]
        shell("settings", "put", "global", "always_finish_activities", finish if finish != "null" else "0")
        shell("pm", "revoke", PACKAGE, permission)
        return_to_chat(instance)
        denied_process = instance.child_pid()
        background(denied_process, "denied", visible=False)
        return_to_chat(instance)
        retained(instance, denied_process)
    finally:
        shell("pm", "grant" if granted else "revoke", PACKAGE, permission)
        for (scope, key), value in original.items():
            if value == "null":
                shell("settings", "delete", scope, key)
            else:
                shell("settings", "put", scope, key, value)


def drive(instance, feature):
    output = instance.directory / feature
    output.mkdir(exist_ok=True)
    instance.journal = output / "actions.jsonl"
    try:
        before = instance.doctor()
        instance.snapshot(feature + "-before")
        {"chat": verify_chat, "tools": verify_tools, "notification": verify_notification}[feature](instance, output)
        instance.snapshot(feature + "-after")
        after = instance.doctor()
        if before["runtime_pid"] != after["runtime_pid"] and feature != "notification":
            raise RuntimeError("agent process changed during the journey")
        (output / "process-proof.json").write_text(json.dumps({"before": before, "after": after}, indent=2), encoding="utf-8")
        (output / "result.txt").write_text("PASS " + feature + "\nexit_code=0\n", encoding="utf-8")
        print("PASS " + feature + ": " + str(output))
    except Exception as error:
        (output / "result.txt").write_text(str(error) + "\nexit_code=1\n", encoding="utf-8")
        raise
    finally:
        instance.journal = None


def prompt(instance, text, expected, label="prompt"):
    instance.doctor()
    if not re.fullmatch(r"[A-Za-z0-9 .,:/_-]+", text):
        raise RuntimeError("Prompt input supports ASCII letters, numbers, spaces and .,:/_- only")
    tree = instance.ready()
    editor = next(node for node in tree.iter("node") if node.get("class") == "android.widget.EditText")
    if editor.get("text"):
        raise RuntimeError("Composer contains an existing draft; refusing to replace it")
    instance.snapshot(label + "-before")
    instance.tap(editor)
    instance.shell("input", "text", text.replace(" ", "%s"))
    tree = instance.snapshot(label + "-typed")
    if not any(node.get("text") == text for node in tree.iter("node")):
        raise RuntimeError("Typed prompt is not visible")
    instance.tap(next(node for node in tree.iter("node") if node.get("text") == "Send"))
    (instance.directory / (label + "-action.json")).write_text(json.dumps({"text": text, "action": "tap Send", "expected": expected}), encoding="utf-8")
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        tree = instance.snapshot(label + "-after")
        texts = [node.get("text", "") for node in tree.iter("node")]
        if "Session unavailable" in texts:
            raise RuntimeError("Session unavailable")
        if "Ready" in texts and re.search(expected, "\n".join(value for value in texts if value != text)):
            print("PASS prompt: " + str(instance.directory))
            return tree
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
