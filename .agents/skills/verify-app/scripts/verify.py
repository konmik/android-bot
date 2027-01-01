import argparse
import hashlib
import json
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
import uuid
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
APK = ROOT / "androidApp/build/outputs/apk/debug/androidApp-debug.apk"
PACKAGE = "com.zoffl.android.bot"
REPORTS = ROOT / "androidApp/build/reports/verify-app"


def app_label():
    settings = (ROOT / "settings.gradle.kts").read_text()
    return json.loads(re.search(r'^rootProject.name\s*=\s*(".*")$', settings, re.MULTILINE).group(1))


def run(command, **kwargs):
    return subprocess.run(
        command,
        check=True,
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=60,
        **kwargs,
    ).stdout.strip()


def select_device(adb, selected=None):
    devices = []
    for line in run([adb, "devices", "-l"]).splitlines()[1:]:
        fields = line.split()
        if len(fields) < 2 or fields[1] != "device":
            continue
        serial = fields[0]
        if selected and serial != selected:
            continue
        command = [adb, "-s", serial]
        name = run(command + ["shell", "getprop", "ro.product.model"])
        if serial.startswith("emulator-"):
            avd = run(command + ["emu", "avd", "name"]).splitlines()[0].strip()
            name += " " + avd
        else:
            name += " " + run(
                command + ["shell", "settings", "get", "global", "device_name"]
            )
        devices.append((serial, name))
    if not devices:
        raise RuntimeError(
            "Selected device is unavailable. No emulator will be started."
        )
    preferred = [device for device in devices if "personal" in device[1].lower()]
    if selected and len(preferred) == 1:
        return preferred[0]
    if selected:
        raise RuntimeError(
            "The selected device must have a name containing 'personal'."
        )
    if len(preferred) == 1:
        return preferred[0]
    raise RuntimeError(
        "Several devices are available without a unique name containing 'personal'. Refusing to guess."
    )


class Instance:
    def __init__(self, directory):
        self.directory = Path(directory).resolve()
        if self.directory.parent != REPORTS.resolve():
            raise RuntimeError("Run directory must be directly inside " + str(REPORTS))
        self.state = json.loads(
            (self.directory / "state.json").read_text(encoding="utf-8")
        )
        self.adb = [self.state["adb"], "-s", self.state["serial"]]
        self.capture_directory = self.directory

    def shell(self, *command):
        if getattr(self, "journal", None):
            with self.journal.open("a", encoding="utf-8") as stream:
                stream.write(
                    json.dumps(
                        {"time": time.time(), "command": self.adb + ["shell", *command]}
                    )
                    + "\n"
                )
        return run(self.adb + ["shell", *command])

    def save(self):
        (self.directory / "state.json").write_text(
            json.dumps(self.state, indent=2), encoding="utf-8"
        )

    def pids(self):
        result = subprocess.run(
            self.adb + ["shell", "pidof", PACKAGE],
            check=False,
            capture_output=True,
            text=True,
            timeout=15,
        )
        return result.stdout.strip()

    def snapshot(self, label):
        remote = self.state["remote_xml"]
        last_error = None
        source = None
        saved = None
        for _ in range(5):
            try:
                self.shell("rm", "-f", remote)
                self.shell("uiautomator", "dump", remote)
                source = self.shell("cat", remote)
                saved = ET.fromstring(source)
                break
            except (subprocess.CalledProcessError, ET.ParseError) as error:
                last_error = error
                time.sleep(0.5)
        if saved is None:
            raise last_error
        for node in saved.iter("node"):
            if node.get("password") == "true":
                node.set("text", "[redacted]")
        (self.capture_directory / (label + ".xml")).write_text(
            ET.tostring(saved, encoding="unicode"), encoding="utf-8"
        )
        result = subprocess.run(
            self.adb + ["exec-out", "screencap", "-p"],
            check=True,
            capture_output=True,
            timeout=20,
        )
        (self.capture_directory / (label + ".png")).write_bytes(result.stdout)
        return ET.fromstring(source)

    def ready(self):
        return self.wait_for(idle, timeout=90)

    def open_chat(self):
        tree = self.wait_for(chat_entry)
        if editor(tree) is None:
            self.tap(
                next(
                    node
                    for node in tree.iter("node")
                    if node.get("text") == "Open chat"
                )
            )
        return self.ready()

    def wait_for(self, predicate, timeout=120):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                tree = self.snapshot("ready")
            except (subprocess.CalledProcessError, ET.ParseError):
                time.sleep(1)
                continue
            if predicate(tree):
                return tree
            time.sleep(1)
        raise RuntimeError("Expected UI state did not appear; inspect ready.xml")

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
            raise RuntimeError(
                "Doctor failed: require matching APK and exactly one associated agent process"
            )
        return {
            "serial": self.state["serial"],
            "name": self.state["name"],
            "apk_hash": installed,
            "app_pid": self.pids(),
            "runtime_pid": self.child_pid(),
        }

    def child_pid(self):
        app_pid = self.pids()
        if not app_pid:
            raise RuntimeError("The app process is not running")
        rows = [
            line.split()
            for line in self.shell("ps", "-A", "-o", "UID,PID,PPID,NAME").splitlines()[
                1:
            ]
        ]
        owner = next(row[0] for row in rows if len(row) == 4 and row[1] == app_pid)
        own = [row for row in rows if len(row) == 4 and row[0] == owner]
        if not any("proot" in row[3] for row in own):
            raise RuntimeError("The app has no packaged Linux runtime")
        children = [row[1] for row in own if row[3] == "node"]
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
                raise RuntimeError(
                    "App PID changed; refusing to stop an unowned process"
                )
        self.shell("rm", "-f", self.state["remote_xml"])
        self.state["cleaned"] = True
        self.save()
        (self.directory / "cleanup.json").write_text(
            json.dumps(
                {
                    "evidence_retained": True,
                    "existing_session_preserved": bool(self.state["original_pid"]),
                }
            ),
            encoding="utf-8",
        )


def launch(adb, selected=None):
    serial, name = select_device(adb, selected)
    REPORTS.mkdir(parents=True, exist_ok=True)
    directory = REPORTS / uuid.uuid4().hex
    directory.mkdir()
    command = [adb, "-s", serial]
    original = subprocess.run(
        command + ["shell", "pidof", PACKAGE],
        check=False,
        capture_output=True,
        text=True,
        timeout=15,
    ).stdout.strip()
    state = {
        "adb": adb,
        "serial": serial,
        "name": name,
        "original_pid": original,
        "apk_hash": hashlib.sha256(APK.read_bytes()).hexdigest(),
        "remote_xml": "/sdcard/app-verify-" + directory.name + ".xml",
    }
    (directory / "state.json").write_text(json.dumps(state, indent=2), encoding="utf-8")
    instance = Instance(directory)
    try:
        installed_probe = subprocess.run(
            command + ["shell", "pm", "path", PACKAGE],
            check=False,
            capture_output=True,
            text=True,
            encoding="utf-8",
            timeout=15,
        )
        installed_path = installed_probe.stdout.strip() if installed_probe.returncode == 0 else ""
        installed_hash = (
            instance.shell(
                "sha256sum", installed_path.removeprefix("package:")
            ).split()[0]
            if installed_path
            else None
        )
        if installed_hash != state["apk_hash"]:
            if original:
                raise RuntimeError(
                    "Running app differs from local build; refusing to replace its session"
                )
            run(command + ["install", "-r", str(APK)])
        instance.state["launched"] = True
        instance.save()
        instance.shell("am", "start", "-W", "-n", PACKAGE + "/com.zoffl.android.bot.MainActivity")
        deadline = time.monotonic() + 10
        while not instance.pids() and time.monotonic() < deadline:
            time.sleep(0.1)
        instance.state["owned_pid"] = instance.pids()
        instance.save()
        instance.open_chat()
        instance.snapshot("launch-ready")
        result = instance.doctor()
        (directory / "launch.json").write_text(
            json.dumps(result, indent=2), encoding="utf-8"
        )
        print(directory)
    except Exception:
        instance.cleanup()
        raise


def texts(tree):
    return [node.get("text") for node in tree.iter("node") if node.get("text")]


def chat_entry(tree):
    visible = texts(tree)
    if editor(tree) is not None or "Open chat" in visible:
        return True
    required = [
        label
        for label in (
            "Grant permissions",
            "Choose a model",
            "Set up device control",
            "Set up screen unlock",
            "Set up web search",
        )
        if label in visible
    ]
    if required:
        raise RuntimeError(
            "Chat setup is incomplete. " + ", ".join(required) + ". See ready.xml."
        )
    return False


def editor(tree):
    return next(
        (
            node
            for node in tree.iter("node")
            if node.get("class") == "android.widget.EditText"
        ),
        None,
    )


def idle(tree):
    field = editor(tree)
    visible = texts(tree)
    descriptions = [node.get("content-desc", "") for node in tree.iter("node")]
    return (
        field is not None
        and field.get("enabled") == "true"
        and "Send" in descriptions
        and "Stop" not in descriptions
        and "Steer" not in visible
        and not any(label in visible for label in ("Opening", "Starting", "Importing"))
        and not any(
            desc.startswith(f"{app_label()} status:")
            for desc in descriptions
        )
    )


def scroll_reply(instance, tree):
    field = editor(tree)
    left, top, right, _bottom = map(int, re.findall(r"\d+", field.get("bounds")))
    x = (left + right) // 2
    instance.shell(
        "input", "swipe", str(x), str(top * 9 // 10), str(x), str(top // 3), "350"
    )


def retained(instance, process):
    if instance.child_pid() != process:
        raise RuntimeError("The associated agent process changed")


def return_to_chat(instance):
    instance.shell("am", "start", "-W", "-n", PACKAGE + "/com.zoffl.android.bot.MainActivity")
    tree = instance.open_chat()
    if not instance.state["original_pid"]:
        instance.state["owned_pid"] = instance.pids()
        instance.save()
    return tree


def verify_chat(instance, output):
    process = instance.child_pid()
    token = "CHAT_" + uuid.uuid4().hex[:10].upper()
    prompt(
        instance, "Reply with only " + token, "(?m)^" + token + "$", label="chat-first"
    )
    prompt(
        instance,
        "Repeat the exact token from your previous reply. Reply with only the token.",
        "(?m)^" + token + "$",
        label="chat-repeat",
    )
    retained(instance, process)
    instance.shell("input", "keyevent", "KEYCODE_HOME")
    return_to_chat(instance)
    instance.wait_for(lambda tree: token in texts(tree))
    retained(instance, process)
    tree = instance.snapshot("chat-before-report")
    report_button = next(
        (
            node
            for node in tree.iter("node")
            if node.get("content-desc") == "Report AI content"
        ),
        None,
    )
    if report_button is None:
        raise RuntimeError("Report AI content button is missing after assistant reply")
    instance.tap(report_button)
    dialog = instance.wait_for(
        lambda current: "Report AI content" in texts(current)
        and "Cancel" in texts(current)
    )
    instance.snapshot("chat-report-dialog")
    instance.tap(
        next(node for node in dialog.iter("node") if node.get("text") == "Cancel")
    )
    instance.wait_for(lambda current: "Report AI content" not in texts(current))
    session_proof(instance, output, token)


def session_proof(instance, output, token, required=()):
    sources = instance.shell(
        "run-as",
        PACKAGE,
        "find",
        "files/linux/data/sessions",
        "-type",
        "f",
        "-name",
        "session.sqlite",
    ).splitlines()
    for source in sources:
        with tempfile.TemporaryDirectory() as temporary:
            local = Path(temporary) / "session.sqlite"
            result = subprocess.run(
                instance.adb + ["exec-out", "run-as", PACKAGE, "cat", source],
                check=True,
                capture_output=True,
                timeout=30,
            )
            local.write_bytes(result.stdout)
            files = instance.shell(
                "run-as", PACKAGE, "ls", str(Path(source).parent).replace("\\", "/")
            ).splitlines()
            if "session.sqlite-wal" in files:
                wal = subprocess.run(
                    instance.adb
                    + ["exec-out", "run-as", PACKAGE, "cat", source + "-wal"],
                    check=True,
                    capture_output=True,
                    timeout=30,
                )
                Path(str(local) + "-wal").write_bytes(wal.stdout)
            connection = sqlite3.connect(local)
            try:
                if connection.execute("PRAGMA integrity_check").fetchone()[0] != "ok":
                    raise RuntimeError(
                        "The persisted conversation database failed its integrity check"
                    )
                tables = [
                    row[0]
                    for row in connection.execute(
                        "SELECT name FROM sqlite_master WHERE type='table'"
                    )
                ]
                records = [
                    str(row)
                    for table in tables
                    for row in connection.execute(
                        'SELECT * FROM "' + table.replace('"', '""') + '"'
                    )
                ]
                if not any(token in row for row in records):
                    continue
                messages = [
                    message
                    for (record,) in connection.execute(
                        "SELECT record FROM entries ORDER BY commit_seq"
                    )
                    for message in json.loads(record).get("model", [])
                ]
                starts = [
                    index
                    for index, message in enumerate(messages)
                    if message.get("role") == "user" and token in json.dumps(message)
                ]
                if not starts:
                    raise RuntimeError(
                        "The persisted token is not associated with a user request"
                    )
                current = messages[starts[-1] :]
                following = next(
                    (
                        index
                        for index, message in enumerate(current[1:], 1)
                        if message.get("role") == "user"
                    ),
                    len(current),
                )
                current = current[:following]
                if not any(
                    message.get("role") == "assistant" and token in json.dumps(message)
                    for message in current
                ):
                    raise RuntimeError(
                        "The persisted request lacks its bot reply"
                    )
                calls = [
                    block
                    for message in current
                    if message.get("role") == "assistant"
                    for block in message.get("content", [])
                    if block.get("type") == "toolCall"
                ]
                results = [
                    message
                    for message in current
                    if message.get("role") == "toolResult"
                ]
                for value in required:
                    matched = [
                        call
                        for call in calls
                        if call.get("name") == "bash"
                        and value in call.get("arguments", {}).get("command", "")
                    ]
                    if not any(
                        result.get("toolCallId") == call.get("id")
                        and result.get("isError") is False
                        for call in matched
                        for result in results
                    ):
                        raise RuntimeError(
                            "The request lacks a successful Bash result for " + value
                        )
                target = sqlite3.connect(output / "conversation.sqlite")
                try:
                    connection.backup(target)
                finally:
                    target.close()
                (output / "session-proof.json").write_text(
                    json.dumps(
                        {
                            "source": source,
                            "token": token,
                            "tables": tables,
                            "required": list(required),
                            "messages": current,
                        },
                        indent=2,
                    ),
                    encoding="utf-8",
                )
                return current
            finally:
                connection.close()
    raise RuntimeError(
        "The verification token was not found in a persisted conversation database"
    )


def verify_tools(instance, output):
    token = "TOOLS_" + uuid.uuid4().hex[:8].upper()
    message = (
        "Make exactly two bash tool calls in one bot reply with no text. "
        "The first command is printf HIDDEN_FIRST and the second command is printf HIDDEN_SECOND. "
        "After both finish reply with only " + token
    )
    tree = prompt(instance, message, "(?m)^" + token + "$", label="tools")
    visible = [value for value in texts(tree) if value != message]
    if "Run commands" not in visible or "2" not in visible or "Done" not in visible:
        raise RuntimeError("Expected collapsed Run commands group with count 2 and Done")
    group_index = max(index for index, text in enumerate(visible) if text == "Run commands")
    if not group_index < visible.index(token):
        raise RuntimeError("Tool group must be between the current prompt and answer")
    if any(
        value in visible
        for value in ("HIDDEN_FIRST", "HIDDEN_SECOND", "Run command", "Arguments", "Output")
    ):
        raise RuntimeError("Raw tool details or ungrouped labels are visible while collapsed")
    group_node = [node for node in tree.iter("node") if node.get("text") == "Run commands"][-1]
    instance.tap(group_node)
    expanded = instance.wait_for(
        lambda current: "printf HIDDEN_FIRST" in texts(current)
        and "printf HIDDEN_SECOND" in texts(current),
        timeout=15,
    )
    instance.snapshot("tools-expanded")
    step_node = [
        node for node in expanded.iter("node") if node.get("text") == "printf HIDDEN_FIRST"
    ][-1]
    instance.tap(step_node)
    instance.wait_for(
        lambda current: "Arguments" in texts(current)
        and "Output" in texts(current)
        and "HIDDEN_FIRST" in [value for value in texts(current) if value != message],
        timeout=15,
    )
    instance.snapshot("tools-step-detail")
    collapse_node = [
        node for node in instance.snapshot("tools-before-collapse").iter("node")
        if node.get("text") == "Run commands"
    ][-1]
    instance.tap(collapse_node)
    instance.wait_for(
        lambda current: "Arguments" not in texts(current)
        and "Output" not in texts(current)
        and "printf HIDDEN_FIRST" not in texts(current)
        and "printf HIDDEN_SECOND" not in texts(current),
        timeout=15,
    )
    instance.shell("input", "keyevent", "KEYCODE_HOME")
    return_to_chat(instance)
    instance.wait_for(
        lambda current: "Run commands" in texts(current)
        and "2" in texts(current)
        and token in texts(current)
    )
    session_proof(
        instance, output, token, ("printf HIDDEN_FIRST", "printf HIDDEN_SECOND")
    )


def verify_notification(instance, output):
    permission = "android.permission.POST_NOTIFICATIONS"
    shell = instance.shell

    def dismiss_keyboard():
        keyboard = shell("dumpsys", "input_method")
        if "mInputShown=true" in keyboard:
            shell("input", "keyevent", "KEYCODE_BACK")

    def wait_foreground(label, expected_foreground=True, visible=True, timeout=15):
        deadline = time.monotonic() + timeout
        last_error = None
        while time.monotonic() < deadline:
            try:
                services = shell("dumpsys", "activity", "services", PACKAGE)
                (output / (label + "-services.txt")).write_text(services, encoding="utf-8")
                is_fg = ".SessionService" in services and "isForeground=true" in services
                if is_fg != expected_foreground:
                    raise RuntimeError(
                        "Expected foreground=" + str(expected_foreground) + " for SessionService"
                    )
                notifications = shell("dumpsys", "notification", "--noredact")
                (output / (label + "-notifications.txt")).write_text(
                    notifications, encoding="utf-8"
                )
                active = notifications.split("Notification List:", 1)[-1].split(
                    "Historical Notifications", 1
                )[0]
                has_record = bool(
                    re.search(
                        r"NotificationRecord\([^\n]*pkg=com\.zoffl\.android\.bot\b", active
                    )
                )
                if expected_foreground and visible and not has_record:
                    raise RuntimeError("The agent notification is missing")
                if not visible and has_record:
                    raise RuntimeError("Unexpected agent notification is visible")
                return
            except RuntimeError as error:
                last_error = error
                time.sleep(0.5)
        raise last_error

    def background(process, label, visible=True):
        shell("input", "keyevent", "KEYCODE_HOME")
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            retained(instance, process)
            time.sleep(min(1, max(0, deadline - time.monotonic())))
        wait_foreground(label, expected_foreground=True, visible=visible)
        retained(instance, process)

    def sync_owned_pid():
        if not instance.state["original_pid"]:
            deadline = time.monotonic() + 10
            while not instance.pids() and time.monotonic() < deadline:
                time.sleep(0.1)
            instance.state["owned_pid"] = instance.pids()
            instance.save()

    permissions = shell("dumpsys", "package", PACKAGE)
    granted = bool(re.search(re.escape(permission) + r": granted=true", permissions))
    settings = [
        ("system", "user_rotation"),
        ("system", "accelerometer_rotation"),
        ("global", "always_finish_activities"),
    ]
    original = {
        (scope, key): shell("settings", "get", scope, key) for scope, key in settings
    }
    try:
        tree = instance.ready()
        field = editor(tree)
        if field.get("text"):
            raise RuntimeError(
                "Composer contains an existing draft; refusing to replace it"
            )
        shell("pm", "grant", PACKAGE, permission)
        return_to_chat(instance)
        process = instance.child_pid()
        wait_foreground("visible", expected_foreground=False, visible=False)
        tree = instance.ready()
        field = editor(tree)
        instance.tap(field)
        draft = "NotificationDraft"
        shell("input", "text", draft)
        instance.snapshot("notification-draft")
        background(process, "home")
        shell("cmd", "statusbar", "expand-notifications")
        tree = instance.wait_for(lambda current: app_label() in texts(current), timeout=20)
        instance.snapshot("notification-shade")
        instance.tap(
            next(node for node in tree.iter("node") if node.get("text") == app_label())
        )
        tree = instance.ready()
        retained(instance, process)
        field = editor(tree)
        if field.get("text") != draft:
            raise RuntimeError("Returning from notification lost the unsent draft")
        instance.snapshot("notification-returned")
        instance.tap(field)
        shell("input", "keyevent", "KEYCODE_MOVE_END")
        shell("input", "keyevent", *(["KEYCODE_DEL"] * len(draft)))
        dismiss_keyboard()
        shell("settings", "put", "system", "accelerometer_rotation", "0")
        for value in ("1", "0"):
            shell("settings", "put", "system", "user_rotation", value)
            time.sleep(2)
            instance.ready()
            retained(instance, process)
        for cycle in range(3):
            shell("input", "keyevent", "KEYCODE_BACK")
            instance.wait_for(lambda current: "Open chat" in texts(current), timeout=15)
            wait_foreground("back-main-" + str(cycle), expected_foreground=False, visible=False)
            shell("input", "keyevent", "KEYCODE_BACK")
            wait_foreground("back-" + str(cycle), expected_foreground=True, visible=True)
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
        shell(
            "settings",
            "put",
            "global",
            "always_finish_activities",
            finish if finish != "null" else "0",
        )
        shell("pm", "revoke", PACKAGE, permission)
        shell("am", "start", "-W", "-n", PACKAGE + "/com.zoffl.android.bot.MainActivity")
        sync_owned_pid()
        instance.wait_for(lambda current: "Grant permissions" in texts(current), timeout=20)
        deadline = time.monotonic() + 30
        denied_process = None
        while time.monotonic() < deadline:
            try:
                denied_process = instance.child_pid()
                break
            except RuntimeError:
                time.sleep(0.5)
        if not denied_process:
            raise RuntimeError("Agent process did not start after revoking notification permission")
        background(denied_process, "denied", visible=False)
        shell("am", "start", "-W", "-n", PACKAGE + "/com.zoffl.android.bot.MainActivity")
        instance.wait_for(lambda current: "Grant permissions" in texts(current), timeout=20)
        retained(instance, denied_process)
    finally:
        try:
            tree = instance.snapshot("notification-cleanup")
            field = editor(tree)
            if field is not None and field.get("text") == "NotificationDraft":
                instance.tap(field)
                shell("input", "keyevent", "KEYCODE_MOVE_END")
                shell(
                    "input", "keyevent", *(["KEYCODE_DEL"] * len("NotificationDraft"))
                )
                dismiss_keyboard()
        finally:
            shell("pm", "grant" if granted else "revoke", PACKAGE, permission)
            for (scope, key), value in original.items():
                if value == "null":
                    shell("settings", "delete", scope, key)
                else:
                    shell("settings", "put", scope, key, value)
            if granted:
                return_to_chat(instance)
            else:
                sync_owned_pid()


def open_link(instance, output, label):
    links = []
    for attempt in range(8):
        tree = instance.snapshot(label + "-before-" + str(attempt))
        links = [node for node in tree.iter("node") if node.get("text") == label]
        if links:
            break
        scroll_reply(instance, tree)
    if len(links) != 1:
        raise RuntimeError("The response must expose one visible link labeled " + label)
    instance.tap(links[0])
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        activities = instance.shell("dumpsys", "activity", "activities")
        resumed = [
            line for line in activities.splitlines() if "topResumedActivity=" in line
        ]
        if resumed and all(PACKAGE not in line for line in resumed):
            default_browser = instance.shell(
                "cmd",
                "package",
                "resolve-activity",
                "--brief",
                "-a",
                "android.intent.action.VIEW",
                "-c",
                "android.intent.category.BROWSABLE",
                "-d",
                "https://",
            )
            (output / (label + "-activity.txt")).write_text(
                "DEFAULT_BROWSER:\n" + default_browser + "\n\n" + activities,
                encoding="utf-8",
            )
            instance.snapshot(label + "-opened")
            instance.shell("input", "keyevent", "KEYCODE_BACK")
            return_to_chat(instance)
            return
        time.sleep(0.5)
    raise RuntimeError("The rendered link did not open an external Android activity")


def verify_markdown(instance, output):
    token = "FORMAT_" + uuid.uuid4().hex[:8].upper()
    link_label = "Website" + token.removeprefix("FORMAT_")
    message = (
        "Reply using Markdown. A heading "
        + token
        + ". A two column table Name Value with row Result 42. A bold word Bold. A code block with printf hello. "
        + "Put only a Markdown link labeled "
        + link_label
        + " to https://example.com in its own final paragraph with no other text or punctuation."
    )
    tree = prompt(instance, message, "(?m)^" + token + "$", label="markdown")
    visible = "\n".join(value for value in texts(tree) if value != message)
    if not all(value in visible for value in ("Name", "Value", "Result", "42")):
        raise RuntimeError("The model response omitted the required table cells")
    open_link(instance, output, link_label)
    session_proof(instance, output, token)


def verify_search(instance, output):
    token = "SEARCH_" + uuid.uuid4().hex[:8].upper()
    link_label = "Source" + token.removeprefix("SEARCH_")
    message = (
        "Use your web-search skill to search for DeepSeek Search API documentation. Reply with "
        + token
        + " in one paragraph and only a Markdown source link labeled "
        + link_label
        + " in a separate paragraph with no other text or punctuation."
    )
    tree = prompt(instance, message, "(?m)^.*" + token + ".*$", label="search")
    visible = [value for value in texts(tree) if value != message]
    if not any(value in ("Run command", "Run commands") for value in visible):
        raise RuntimeError("The search response has no collapsed tool row")
    session_proof(instance, output, token, ("search.mjs",))
    open_link(instance, output, link_label)


def verify_device(instance, output):
    tree = instance.ready()
    instance.tap(
        next(node for node in tree.iter("node") if node.get("content-desc") == "Back")
    )
    tree = instance.wait_for(
        lambda current: any(
            node.get("content-desc") == "Settings" for node in current.iter("node")
        )
    )
    instance.tap(
        next(node for node in tree.iter("node") if node.get("content-desc") == "Settings")
    )
    tree = instance.wait_for(lambda current: "Device control" in texts(current))
    instance.snapshot("device-settings")
    instance.tap(
        next(
            node
            for node in tree.iter("node")
            if node.get("text") == "Device control"
        )
    )
    tree = instance.wait_for(
        lambda current: "Android debugging" in texts(current)
        and "Keep virtual screen always on" in texts(current)
    )
    instance.snapshot("device-control")
    instance.tap(
        next(
            node
            for node in tree.iter("node")
            if node.get("text") == "Android debugging"
        )
    )
    statuses = {
        "Connected",
        "Authorization timeout enabled",
        "Waiting for Wireless debugging",
        "Disconnected",
    }
    tree = instance.wait_for(
        lambda current: "Android debugging" in texts(current)
        and "Pair this phone" in texts(current)
        and any(value in statuses for value in texts(current))
    )
    instance.snapshot("device-setup")
    (output / "activity.txt").write_text(
        instance.shell("dumpsys", "activity", "activities"), encoding="utf-8"
    )
    instance.tap(
        next(node for node in tree.iter("node") if node.get("content-desc") == "Back")
    )
    tree = instance.wait_for(
        lambda current: "Device control" in texts(current)
        and "Android debugging" in texts(current)
    )
    instance.tap(
        next(node for node in tree.iter("node") if node.get("content-desc") == "Back")
    )
    tree = instance.wait_for(
        lambda current: "Settings" in texts(current)
        and "Device control" in texts(current)
    )
    instance.tap(
        next(node for node in tree.iter("node") if node.get("content-desc") == "Back")
    )
    return_to_chat(instance)


def find_switch_for_row(tree, row_title):
    row_node = next(
        (node for node in tree.iter("node") if node.get("text") == row_title),
        None,
    )
    if row_node is None:
        return None
    _l, rtop, _r, rbottom = map(int, re.findall(r"\d+", row_node.get("bounds")))
    row_mid = (rtop + rbottom) // 2
    switches = [
        node
        for node in tree.iter("node")
        if node.get("checkable") == "true"
        or node.get("class") == "android.widget.Switch"
    ]
    best = None
    best_dist = 10**9
    for sw in switches:
        _sl, stop, _sr, sbottom = map(int, re.findall(r"\d+", sw.get("bounds")))
        dist = abs(((stop + sbottom) // 2) - row_mid)
        if dist < best_dist:
            best = sw
            best_dist = dist
    return best


def scroll_down(instance, tree):
    size = instance.shell("wm", "size")
    match = re.search(r"(\d+)x(\d+)", size)
    width, height = (int(match.group(1)), int(match.group(2))) if match else (1080, 2400)
    instance.shell(
        "input",
        "swipe",
        str(width // 2),
        str(height * 3 // 4),
        str(width // 2),
        str(height // 4),
        "350",
    )


def open_settings_from_main(instance):
    tree = instance.wait_for(
        lambda current: any(
            node.get("content-desc") == "Settings" for node in current.iter("node")
        )
    )
    instance.tap(
        next(node for node in tree.iter("node") if node.get("content-desc") == "Settings")
    )
    return instance.wait_for(
        lambda current: "Providers and models" in texts(current)
        and "Device control" in texts(current)
    )


def scroll_to_telemetry(instance):
    for attempt in range(5):
        tree = instance.snapshot("settings-scroll-" + str(attempt))
        visible = texts(tree)
        if "Analytics and crash reports" in visible and "Open-source licenses" in visible:
            return tree
        scroll_down(instance, tree)
    raise RuntimeError("System telemetry settings did not appear after scrolling")


def verify_settings(instance, output):
    tree = instance.ready()
    instance.tap(
        next(node for node in tree.iter("node") if node.get("content-desc") == "Back")
    )
    tree = open_settings_from_main(instance)
    instance.snapshot("settings-top")
    tree = scroll_to_telemetry(instance)
    instance.snapshot("settings-system")
    visible = texts(tree)
    for label in (
        "App information",
        "Analytics and crash reports",
        "Data policy",
        "Open-source licenses",
    ):
        if label not in visible:
            raise RuntimeError("Missing System settings row: " + label)
    switch = find_switch_for_row(tree, "Analytics and crash reports")
    if switch is None:
        raise RuntimeError("Analytics and crash reports switch not found")
    initial_checked = switch.get("checked")
    toggled_checked = "false" if initial_checked == "true" else "true"
    changed = False
    try:
        instance.tap(switch)
        instance.wait_for(
            lambda current: (
                (sw := find_switch_for_row(current, "Analytics and crash reports"))
                is not None
                and sw.get("checked") == toggled_checked
            )
        )
        changed = True
        instance.snapshot("settings-telemetry-toggled")
        back = instance.snapshot("settings-before-reopen")
        instance.tap(
            next(node for node in back.iter("node") if node.get("content-desc") == "Back")
        )
        open_settings_from_main(instance)
        reopened = scroll_to_telemetry(instance)
        reopened_switch = find_switch_for_row(reopened, "Analytics and crash reports")
        if reopened_switch is None or reopened_switch.get("checked") != toggled_checked:
            raise RuntimeError("Analytics and crash reports toggle did not persist")
        instance.snapshot("settings-telemetry-persisted")
        instance.tap(
            next(
                node
                for node in reopened.iter("node")
                if node.get("text") == "App information"
            )
        )
        app_info = instance.wait_for(
            lambda current: "App information" in texts(current)
            and "Version" in texts(current)
        )
        instance.snapshot("settings-app-info")
        instance.tap(
            next(
                node for node in app_info.iter("node") if node.get("content-desc") == "Back"
            )
        )
        instance.wait_for(lambda current: "Settings" in texts(current))
    finally:
        if changed:
            restored = scroll_to_telemetry(instance)
            restore_switch = find_switch_for_row(restored, "Analytics and crash reports")
            if restore_switch is not None and restore_switch.get("checked") != initial_checked:
                instance.tap(restore_switch)
                instance.wait_for(
                    lambda current: (
                        (sw := find_switch_for_row(current, "Analytics and crash reports"))
                        is not None
                        and sw.get("checked") == initial_checked
                    )
                )
        current = instance.snapshot("settings-before-exit")
        back_node = next(
            (node for node in current.iter("node") if node.get("content-desc") == "Back"),
            None,
        )
        if back_node is not None and "Open chat" not in texts(current):
            instance.tap(back_node)
        return_to_chat(instance)


def drive(instance, feature):
    output = instance.directory / (feature + "-" + uuid.uuid4().hex[:8])
    output.mkdir()
    instance.capture_directory = output
    instance.journal = output / "actions.jsonl"
    try:
        before = instance.doctor()
        instance.snapshot(feature + "-before")
        {
            "chat": verify_chat,
            "tools": verify_tools,
            "notification": verify_notification,
            "markdown": verify_markdown,
            "search": verify_search,
            "device": verify_device,
            "settings": verify_settings,
        }[feature](instance, output)
        instance.snapshot(feature + "-after")
        after = instance.doctor()
        if before["runtime_pid"] != after["runtime_pid"] and feature != "notification":
            raise RuntimeError("agent process changed during the journey")
        (output / "process-proof.json").write_text(
            json.dumps({"before": before, "after": after}, indent=2), encoding="utf-8"
        )
        (output / "result.txt").write_text(
            "PASS " + feature + "\nexit_code=0\n", encoding="utf-8"
        )
        print("PASS " + feature + ": " + str(output))
    except Exception as error:
        (output / "result.txt").write_text(
            str(error) + "\nexit_code=1\n", encoding="utf-8"
        )
        raise
    finally:
        instance.journal = None
        instance.capture_directory = instance.directory


def prompt(instance, text, expected, label="prompt"):
    instance.doctor()
    if not re.fullmatch(r"[A-Za-z0-9 .,:/_-]+", text):
        raise RuntimeError(
            "Prompt input supports ASCII letters, numbers, spaces and .,:/_- only"
        )
    tree = instance.ready()
    editor = next(
        node
        for node in tree.iter("node")
        if node.get("class") == "android.widget.EditText"
    )
    if editor.get("text"):
        raise RuntimeError(
            "Composer contains an existing draft; refusing to replace it"
        )
    instance.snapshot(label + "-before")
    instance.tap(editor)
    instance.shell("input", "text", text.replace(" ", "%s"))
    tree = instance.snapshot(label + "-typed")
    if not any(node.get("text") == text for node in tree.iter("node")):
        raise RuntimeError("Typed prompt is not visible")
    instance.tap(
        next(node for node in tree.iter("node") if node.get("content-desc") == "Send")
    )
    keyboard = instance.shell("dumpsys", "input_method")
    if "mInputShown=true" in keyboard:
        instance.shell("input", "keyevent", "KEYCODE_BACK")
    (instance.capture_directory / (label + "-action.json")).write_text(
        json.dumps({"text": text, "action": "tap Send", "expected": expected}),
        encoding="utf-8",
    )
    deadline = time.monotonic() + 120
    scrolls = 0
    while time.monotonic() < deadline:
        tree = instance.snapshot(label + "-after")
        visible_texts = [node.get("text", "") for node in tree.iter("node")]
        if idle(tree) and re.search(
            expected, "\n".join(value for value in visible_texts if value != text)
        ):
            print("PASS prompt: " + str(instance.capture_directory))
            return tree
        if idle(tree) and scrolls < 5:
            scroll_reply(instance, tree)
            scrolls += 1
        time.sleep(1)
    raise RuntimeError("Expected bot reply did not appear")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "action", choices=["launch", "doctor", "drive", "prompt", "snapshot", "cleanup"]
    )
    parser.add_argument("--run", type=Path)
    parser.add_argument("--serial")
    parser.add_argument(
        "--feature",
        choices=[
            "chat",
            "tools",
            "notification",
            "markdown",
            "search",
            "device",
            "settings",
        ],
        default="chat",
    )
    parser.add_argument("--text")
    parser.add_argument("--expect")
    args = parser.parse_args()
    if args.action == "launch":
        adb = shutil.which("adb")
        if not adb:
            raise RuntimeError("adb must be on PATH")
        launch(adb, args.serial)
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
            instance.capture_directory = instance.directory / (
                "prompt-" + uuid.uuid4().hex[:8]
            )
            instance.capture_directory.mkdir()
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
    except (
        OSError,
        RuntimeError,
        ValueError,
        subprocess.SubprocessError,
        sqlite3.Error,
        ET.ParseError,
    ) as error:
        print("ERROR: " + str(error), file=sys.stderr)
        sys.exit(1)
