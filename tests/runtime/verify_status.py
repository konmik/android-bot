import argparse
import json
from pathlib import Path
import re
import subprocess
import time
import uuid
import xml.etree.ElementTree as ET


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--device", required=True)
    args = parser.parse_args()
    adb = ["adb", "-s", args.device]

    def shell(*command):
        return subprocess.check_output(adb + ["shell", *command], text=True, encoding="utf-8", timeout=30).strip()

    name = subprocess.check_output(adb + ["emu", "avd", "name"], text=True, timeout=15) if args.device.startswith("emulator-") else shell("settings", "get", "global", "device_name")
    assert "personal" in name.lower(), "Only the personal device may be used"
    output = Path(__file__).resolve().parents[2] / "androidApp/build/reports/pi-status" / uuid.uuid4().hex
    output.mkdir(parents=True)
    remote = "/sdcard/pi-status-" + output.name + ".xml"
    token = "STATUS_" + uuid.uuid4().hex[:8].upper()

    def snapshot(label):
        deadline = time.monotonic() + 15
        while True:
            dump = shell("uiautomator", "dump", remote)
            if "UI hierchary dumped to" in dump:
                source = shell("cat", remote)
                break
            assert time.monotonic() < deadline, "The app must expose its accessibility hierarchy"
            time.sleep(0.2)
        (output / (label + ".xml")).write_text(source, encoding="utf-8")
        (output / (label + ".png")).write_bytes(subprocess.check_output(adb + ["exec-out", "screencap", "-p"], timeout=20))
        return ET.fromstring(source)

    def tap(node):
        left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
        shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))

    def editor(tree):
        return next((node for node in tree.iter("node") if node.get("class") == "android.widget.EditText"), None)

    def statuses(tree):
        return [node for node in tree.iter("node") if node.get("content-desc", "").startswith("Pi status")]

    def wait_for(predicate, label, timeout=90):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            tree = snapshot(label)
            if predicate(tree):
                return tree
        raise AssertionError("Timed out waiting for " + label)

    try:
        shell("am", "start", "-n", "com.zoffl.mybot/.MainActivity")
        tree = snapshot("opened")
        deny = next((node for node in tree.iter("node") if node.get("resource-id", "").endswith(":id/permission_deny_button")), None)
        if deny is not None:
            tap(deny)
            tree = snapshot("permission-dismissed")
        entry = next((node for node in tree.iter("node") if node.get("text") == "Open chat"), None)
        if entry is not None:
            tap(entry)
        tree = wait_for(lambda tree: editor(tree) is not None and editor(tree).get("enabled") == "true", "idle-before")
        assert not editor(tree).get("text"), "The existing draft must be empty"
        assert not statuses(tree), "Idle must not show a Pi activity indicator"
        title_bounds_before = next(node.get("bounds") for node in tree.iter("node") if node.get("text") == "Chat")
        app_pid = shell("pidof", "com.zoffl.mybot")
        tap(editor(tree))
        message = "Use bash to run sleep 10. Then reply with only " + token + "."
        shell("input", "text", message.replace(" ", "%s"))
        tree = snapshot("typed")
        tap(next(node for node in tree.iter("node") if node.get("content-desc") == "Send"))
        tree = wait_for(lambda tree: any("Working" in node.get("content-desc", "") for node in statuses(tree)), "working")
        status = statuses(tree)[0]
        title = next(node for node in tree.iter("node") if node.get("text") == "Chat")
        assert title.get("bounds") == title_bounds_before, "The title must not move when Pi starts working"
        assert not any(node.get("text") == "Working" for node in tree.iter("node")), "Only the status icon may be visible"
        status_bounds = list(map(int, re.findall(r"\d+", status.get("bounds"))))
        title_bounds = list(map(int, re.findall(r"\d+", title.get("bounds"))))
        assert status_bounds[0] >= title_bounds[2], "The status icon must appear to the right of the title"
        parents = {child: parent for parent in tree.iter() for child in parent}
        header = title
        while not any(node.get("content-desc") == "Back" for node in header.iter("node")):
            header = parents[header]
        header_bounds = list(map(int, re.findall(r"\d+", header.get("bounds"))))
        assert header_bounds[0] <= status_bounds[0] < status_bounds[2] <= header_bounds[2] and header_bounds[1] <= status_bounds[1] < status_bounds[3] <= header_bounds[3], "The status must appear in the top bar"
        assert editor(tree).get("enabled") == "false", "The composer must remain disabled while Pi works"
        frames = []
        for index in range(6):
            path = output / ("animation-" + str(index) + ".png")
            path.write_bytes(subprocess.check_output(adb + ["exec-out", "screencap", "-p"], timeout=20))
            frames.append(path.name)
            time.sleep(0.12)
        tree = wait_for(
            lambda tree: not statuses(tree) and editor(tree) is not None and editor(tree).get("enabled") == "true" and any(node.get("text") == token for node in tree.iter("node")),
            "idle-after",
            timeout=150,
        )
        assert shell("pidof", "com.zoffl.mybot") == app_pid, "The app process must survive the request"
        assert next(node.get("bounds") for node in tree.iter("node") if node.get("text") == "Chat") == title_bounds_before, "The title must not move when Pi finishes"
        (output / "result.json").write_text(json.dumps({"device": args.device, "token": token, "working_bounds": status_bounds, "animation_frames": frames, "idle_after": True}, indent=2), encoding="utf-8")
        print("PASS. Native Pi working status appears in the top bar and clears after the live reply.")
        print(output)
    finally:
        shell("rm", "-f", remote)


if __name__ == "__main__":
    main()
