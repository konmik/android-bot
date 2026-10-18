import argparse
from pathlib import Path
import re
import shutil
import subprocess
import time
import uuid
import xml.etree.ElementTree as ET


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--device", default="emulator-5554")
    parser.add_argument("--adb", default=shutil.which("adb"))
    args = parser.parse_args()
    if not args.adb:
        parser.error("Pass --adb with the Android SDK adb executable")
    adb = [args.adb, "-s", args.device]
    reports = Path(__file__).resolve().parents[2] / "androidApp/build/reports/pi-tools"
    reports.mkdir(parents=True, exist_ok=True)

    def shell(*command):
        return subprocess.check_output(adb + ["shell", *command], text=True, encoding="utf-8")

    def snapshot():
        shell("uiautomator", "dump", "/sdcard/mybot-tools.xml")
        source = shell("cat", "/sdcard/mybot-tools.xml")
        (reports / "chat.xml").write_text(source, encoding="utf-8")
        return ET.fromstring(source)

    def texts(tree):
        return [node.get("text") for node in tree.iter("node") if node.get("text")]

    def wait_for(predicate):
        deadline = time.monotonic() + 120
        while time.monotonic() < deadline:
            try:
                tree = snapshot()
            except (subprocess.CalledProcessError, ET.ParseError):
                time.sleep(0.5)
                continue
            if "Session unavailable" in texts(tree):
                raise AssertionError("The Pi session failed")
            if predicate(tree):
                return tree
            time.sleep(0.5)
        raise AssertionError("Tool chat did not reach the expected state. Inspect chat.xml")

    def tap(node):
        left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
        shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))

    shell("am", "start", "-n", "com.zoffl.mybot/.MainActivity")
    tree = wait_for(lambda tree: "DeepSeek · Ready" in texts(tree))
    editor = next(node for node in tree.iter("node") if node.get("class") == "android.widget.EditText")
    if editor.get("text"):
        raise AssertionError("The chat composer must be empty before verification")
    tap(editor)
    token = "TOOLS_" + uuid.uuid4().hex[:8].upper()
    prompt = (
        "Make exactly two bash tool calls in one assistant message with no text. "
        "The first command is printf HIDDEN_FIRST and the second command is printf HIDDEN_SECOND. "
        "After both finish reply with only " + token
    )
    shell("input", "text", prompt.replace(" ", "%s"))
    tree = wait_for(lambda tree: prompt in texts(tree))
    tap(next(node for node in tree.iter("node") if node.get("text") == "Send"))
    tree = wait_for(lambda tree: "DeepSeek · Ready" in texts(tree) and token in texts(tree))
    visible = texts(tree)
    assert "Tool [2]" in visible, f"Expected Tool [2], saw {visible}"
    group_index = max(index for index, text in enumerate(visible) if text == "Tool [2]")
    assert visible.index(prompt) < group_index < visible.index(token), "The current calls must be grouped between the prompt and reply"
    assert "HIDDEN_FIRST" not in visible, "The first tool result is visible"
    assert "HIDDEN_SECOND" not in visible, "The second tool result is visible"
    assert "Tool" not in visible, "An uncollapsed tool label is visible"
    assert "…" not in visible, "An empty assistant bubble is visible"
    shell("input", "keyevent", "KEYCODE_HOME")
    shell("am", "start", "-n", "com.zoffl.mybot/.MainActivity")
    wait_for(lambda tree: "Tool [2]" in texts(tree) and token in texts(tree))
    (reports / "chat.png").write_bytes(subprocess.check_output(adb + ["exec-out", "screencap", "-p"]))
    print("PASS. Two real Bash calls show Tool [2], hide results, and remain collapsed after returning to chat.")


if __name__ == "__main__":
    main()
