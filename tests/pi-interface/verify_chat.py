import argparse
from pathlib import Path
import re
import shutil
import subprocess
import time
import uuid
import xml.etree.ElementTree as ET


def main():
    root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser()
    parser.add_argument("--device", default="emulator-5554")
    parser.add_argument("--adb", default=shutil.which("adb"))
    args = parser.parse_args()
    if not args.adb:
        parser.error("Pass --adb with the Android SDK adb executable")
    adb = [args.adb, "-s", args.device]
    artifacts = root / "androidApp/build/reports/pi-interface"
    artifacts.mkdir(parents=True, exist_ok=True)

    def shell(*command):
        return subprocess.check_output(adb + ["shell", *command], text=True, encoding="utf-8")

    def snapshot():
        result = shell("uiautomator", "dump", "/sdcard/mybot-verification.xml")
        if "dumped to:" not in result:
            raise RuntimeError("The emulator accessibility tree is not ready")
        source = shell("cat", "/sdcard/mybot-verification.xml")
        (artifacts / "chat.xml").write_text(source, encoding="utf-8")
        return ET.fromstring(source)

    def texts(tree):
        return [node.get("text") for node in tree.iter("node") if node.get("text")]

    def wait_for(predicate, timeout=120):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                tree = snapshot()
            except (RuntimeError, subprocess.CalledProcessError, ET.ParseError):
                time.sleep(0.5)
                continue
            if predicate(tree):
                return tree
            if "Session unavailable" in texts(tree):
                raise AssertionError("Session failed. Inspect the saved chat.xml")
            time.sleep(0.5)
        raise AssertionError("Chat did not reach the expected state. Inspect the saved chat.xml")

    def tap(node):
        left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
        shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))

    def send(prompt):
        tree = wait_for(lambda tree: "DeepSeek · Ready" in texts(tree))
        editor = next(node for node in tree.iter("node") if node.get("class") == "android.widget.EditText")
        if editor.get("text"):
            raise AssertionError("The chat composer must be empty before verification")
        tap(editor)
        shell("input", "text", prompt.replace(" ", "%s"))
        tree = wait_for(lambda tree: any(node.get("text") == prompt for node in tree.iter("node")))
        tap(next(node for node in tree.iter("node") if node.get("text") == "Send"))
        wait_for(lambda tree: "DeepSeek · Ready" in texts(tree) and token in texts(tree))

    def child_pid():
        app_pid = shell("pidof", "com.zoffl.mybot").strip()
        children = [line.split() for line in shell("ps", "-A", "-o", "PID,PPID,NAME").splitlines()[1:]]
        matches = [row[0] for row in children if row[1] == app_pid and row[2] == "pi-rpc"]
        if len(matches) != 1:
            raise AssertionError(f"Expected one pi-durable process, found {len(matches)}")
        return matches[0]

    shell("am", "start", "-n", "com.zoffl.mybot/.MainActivity")
    wait_for(lambda tree: "DeepSeek · Ready" in texts(tree))
    process = child_pid()
    token = "PI_" + uuid.uuid4().hex[:10].upper()
    send("Reply with only " + token)
    send("Repeat the exact token from your previous reply. Reply with only the token.")
    tree = wait_for(lambda tree: texts(tree).count(token) >= 2)
    if child_pid() != process:
        raise AssertionError("The chat replaced its associated pi-durable process")
    shell("input", "keyevent", "KEYCODE_HOME")
    shell("am", "start", "-n", "com.zoffl.mybot/.MainActivity")
    wait_for(lambda tree: texts(tree).count(token) >= 2)
    if child_pid() != process:
        raise AssertionError("Returning to chat replaced the pi-durable process")
    screenshot = subprocess.check_output(adb + ["exec-out", "screencap", "-p"])
    (artifacts / "chat.png").write_bytes(screenshot)
    print("PASS. Two real DeepSeek replies retained the same token, history, and pi-durable process.")


if __name__ == "__main__":
    main()
