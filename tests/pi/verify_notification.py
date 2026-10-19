import argparse
from pathlib import Path
import re
import shutil
import subprocess
import time
import xml.etree.ElementTree as ET


def main():
    root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser()
    parser.add_argument("--device", default="emulator-5554")
    parser.add_argument("--adb", default=shutil.which("adb"))
    parser.add_argument("--background-seconds", type=float, default=15)
    args = parser.parse_args()
    if not args.adb:
        parser.error("Pass --adb with the Android SDK adb executable")
    if args.background_seconds <= 0:
        parser.error("--background-seconds must be positive")
    adb = [args.adb, "-s", args.device]
    package = "com.zoffl.mybot"
    permission = "android.permission.POST_NOTIFICATIONS"
    artifacts = root / "androidApp/build/reports/pi-notification"
    artifacts.mkdir(parents=True, exist_ok=True)

    def shell(*command):
        return subprocess.check_output(adb + ["shell", *command], text=True, encoding="utf-8")

    def snapshot():
        result = shell("uiautomator", "dump", "/sdcard/mybot-notification.xml")
        if "dumped to:" not in result:
            raise RuntimeError("The accessibility tree is not ready")
        source = shell("cat", "/sdcard/mybot-notification.xml")
        (artifacts / "screen.xml").write_text(source, encoding="utf-8")
        return ET.fromstring(source)

    def tap(node):
        left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
        shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))

    def wait_for(predicate, timeout=120):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                tree = snapshot()
                deny = next((node for node in tree.iter("node") if node.get("resource-id", "").endswith(":id/permission_deny_button")), None)
                if deny is not None:
                    tap(deny)
                    continue
                if predicate(tree):
                    return tree
                if any(node.get("text") == "Session unavailable" for node in tree.iter("node")):
                    raise AssertionError("Pi session failed. Inspect screen.xml")
            except (RuntimeError, subprocess.CalledProcessError, ET.ParseError):
                pass
            time.sleep(0.5)
        raise AssertionError("The expected screen did not appear. Inspect screen.xml")

    def ready():
        return wait_for(lambda tree: any(node.get("text") == "DeepSeek · Ready" for node in tree.iter("node")))

    def launch():
        shell("am", "start", "-n", package + "/.MainActivity")
        ready()

    def child_pid():
        app_pid = shell("pidof", package).strip()
        children = [line.split() for line in shell("ps", "-A", "-o", "PID,PPID,NAME").splitlines()[1:]]
        matches = [row[0] for row in children if row[1] == app_pid and row[2] == "pi-rpc"]
        if len(matches) != 1:
            raise AssertionError(f"Expected one Pi child process, found {len(matches)}")
        return matches[0]

    def retained(process):
        if child_pid() != process:
            raise AssertionError("Returning to chat replaced the Pi process")

    def foreground(label, notification_visible=True):
        services = shell("dumpsys", "activity", "services", package)
        (artifacts / (label + "-services.txt")).write_text(services, encoding="utf-8")
        if ".PiService" not in services or "isForeground=true" not in services:
            raise AssertionError("Pi service is not running in the foreground")
        notifications = shell("dumpsys", "notification", "--noredact")
        (artifacts / (label + "-notifications.txt")).write_text(notifications, encoding="utf-8")
        if notification_visible:
            active = notifications.split("Notification List:", 1)[-1].split("Historical Notifications", 1)[0]
            if not re.search(r"NotificationRecord\([^\n]*pkg=com\.zoffl\.mybot\b", active):
                raise AssertionError("The Pi notification is missing")

    def background(process, label, notification_visible=True):
        shell("input", "keyevent", "KEYCODE_HOME")
        deadline = time.monotonic() + args.background_seconds
        while time.monotonic() < deadline:
            retained(process)
            time.sleep(min(1, max(0, deadline - time.monotonic())))
        foreground(label, notification_visible)
        retained(process)

    def tap_notification():
        shell("cmd", "statusbar", "expand-notifications")
        tree = wait_for(lambda tree: any(node.get("text") == "Pi agent" for node in tree.iter("node")), timeout=20)
        node = next(node for node in tree.iter("node") if node.get("text") == "Pi agent")
        tap(node)
        ready()

    permissions = shell("dumpsys", "package", package)
    originally_granted = bool(re.search(re.escape(permission) + r": granted=true", permissions))
    rotation = shell("settings", "get", "system", "user_rotation").strip()
    automatic_rotation = shell("settings", "get", "system", "accelerometer_rotation").strip()
    finish_activities = shell("settings", "get", "global", "always_finish_activities").strip()
    try:
        shell("pm", "grant", package, permission)
        launch()
        process = child_pid()
        tree = ready()
        editor = next(node for node in tree.iter("node") if node.get("class") == "android.widget.EditText")
        if editor.get("text"):
            raise AssertionError("The chat composer must be empty before verification")
        draft = "NotificationDraft"
        tap(editor)
        shell("input", "text", draft)
        background(process, "home")
        tap_notification()
        retained(process)
        tree = ready()
        editor = next(node for node in tree.iter("node") if node.get("class") == "android.widget.EditText")
        if editor.get("text") != draft:
            raise AssertionError("Backgrounding and returning lost the unsent draft")
        tap(editor)
        shell("input", "keyevent", "KEYCODE_MOVE_END")
        shell("input", "keyevent", *(["KEYCODE_DEL"] * len(draft)))
        shell("input", "keyevent", "KEYCODE_BACK")
        shell("settings", "put", "system", "accelerometer_rotation", "0")
        for value in ("1", "0"):
            shell("settings", "put", "system", "user_rotation", value)
            time.sleep(2)
            ready()
            retained(process)
        for cycle in range(3):
            shell("input", "keyevent", "KEYCODE_BACK")
            foreground("back-" + str(cycle))
            launch()
            retained(process)
            background(process, "cycle-" + str(cycle))
            launch()
            retained(process)
        shell("settings", "put", "global", "always_finish_activities", "1")
        background(process, "activity-destroyed")
        launch()
        retained(process)
        shell("settings", "put", "global", "always_finish_activities", finish_activities if finish_activities != "null" else "0")
        shell("pm", "revoke", package, permission)
        launch()
        denied_process = child_pid()
        background(denied_process, "denied", notification_visible=False)
        launch()
        retained(denied_process)
        screenshot = subprocess.check_output(adb + ["exec-out", "screencap", "-p"])
        (artifacts / "chat.png").write_bytes(screenshot)
        print("PASS. Home, notification tap, rotation, activity destruction, and repeated Back/reopen retained one Pi process and the unsent draft; denied notifications retained the foreground service.")
    finally:
        shell("pm", "grant" if originally_granted else "revoke", package, permission)
        for key, value in (("user_rotation", rotation), ("accelerometer_rotation", automatic_rotation)):
            if value == "null":
                shell("settings", "delete", "system", key)
            else:
                shell("settings", "put", "system", key, value)
        if finish_activities == "null":
            shell("settings", "delete", "global", "always_finish_activities")
        else:
            shell("settings", "put", "global", "always_finish_activities", finish_activities)


if __name__ == "__main__":
    main()
