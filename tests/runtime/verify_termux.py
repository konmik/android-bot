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
    parser.add_argument("--backend", choices=["termux", "embedded"], default="termux")
    args = parser.parse_args()
    adb = ["adb", "-s", args.device]
    name = subprocess.check_output(adb + ["emu", "avd", "name"], text=True)
    assert "personal" in name.lower(), "Only the personal device may be used"
    output = Path(__file__).resolve().parents[2] / "androidApp/build/reports" / args.backend / uuid.uuid4().hex
    output.mkdir(parents=True)
    remote = "/sdcard/mybot-termux-" + output.name + ".xml"
    token = args.backend.upper() + "_" + uuid.uuid4().hex[:8].upper()
    workspace = "mybot/workspace" if args.backend == "termux" else "/workspace"

    def shell(*command):
        with (output / "actions.jsonl").open("a", encoding="utf-8") as stream:
            stream.write(json.dumps({"command": list(command)}) + "\n")
        return subprocess.check_output(adb + ["shell", *command], text=True, encoding="utf-8", timeout=30).strip()

    def snapshot(label):
        deadline = time.monotonic() + 15
        while True:
            try:
                if "UI hierchary dumped to" in shell("uiautomator", "dump", remote):
                    break
            except subprocess.CalledProcessError:
                pass
            assert time.monotonic() < deadline, "The app must expose its accessibility hierarchy"
            time.sleep(0.2)
        source = shell("cat", remote)
        (output / (label + ".xml")).write_text(source, encoding="utf-8")
        (output / (label + ".png")).write_bytes(subprocess.check_output(adb + ["exec-out", "screencap", "-p"]))
        return ET.fromstring(source)

    def tap(node):
        left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
        shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))

    def texts(tree):
        return [node.get("text", "") for node in tree.iter("node") if node.get("class") != "android.widget.EditText"]

    def editor(tree):
        return next((node for node in tree.iter("node") if node.get("class") == "android.widget.EditText"), None)

    def idle(tree):
        field = editor(tree)
        return field is not None and field.get("enabled") == "true" and not any(
            node.get("content-desc", "").startswith("Pi status:") for node in tree.iter("node")
        )

    def wait_for(predicate, label, timeout=90):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            tree = snapshot(label)
            if predicate(tree):
                return tree
        raise AssertionError(f"Timed out waiting for {label}; evidence is in {output}")

    def open_chat():
        shell("am", "start", "-n", "com.zoffl.mybot/.MainActivity")
        tree = wait_for(lambda current: editor(current) is not None or
                        any(node.get("text") == "Open chat" for node in current.iter("node")), "opened")
        button = next((node for node in tree.iter("node") if node.get("text") == "Open chat"), None)
        if button is not None:
            tap(button)
        return wait_for(idle, "ready")

    def prompt(text, predicate, label):
        assert re.fullmatch(r"[A-Za-z0-9 ,.:/_-]+", text)
        tree = snapshot(label + "-before")
        field = editor(tree)
        assert field is not None and not field.get("text"), "An existing draft must be preserved"
        tap(field)
        shell("input", "text", text.replace(" ", "%s"))
        tree = snapshot(label + "-typed")
        send = next(node for node in tree.iter("node") if node.get("content-desc") == "Send" or node.get("text") == "Send")
        tap(send)
        wait_for(lambda current: predicate(texts(current)) and idle(current), label + "-reply")

    try:
        if args.backend == "embedded":
            shell("am", "force-stop", "com.termux")
        open_chat()
        prompt("Reply with only " + token, lambda values: token in values, "chat")
        prompt("Use Shell to run node -p process.platform and pwd. Reply with the two outputs.",
               lambda values: any("linux" in value.lower() for value in values) and
               any(workspace in value for value in values), "tools")
        if args.backend == "embedded":
            prompt("Use Shell to install tree with apt-get install -y --no-install-recommends tree then run tree --version. Reply with the tree version.",
                   lambda values: any("tree v" in value for value in values), "install")
        shell("am", "force-stop", "com.zoffl.mybot")
        open_chat()
        wait_for(lambda tree: token in texts(tree) and any(workspace in value for value in texts(tree)), "reconnected")
        app_pid = int(shell("pidof", "com.zoffl.mybot"))
        rows = shell("ps", "-A", "-o", "PID,PPID,NAME").splitlines()[1:]
        children = [row.split() for row in rows if len(row.split()) >= 3 and row.split()[1] == str(app_pid)]
        if args.backend == "termux":
            assert not any("pi-rpc" in row[2] or "node" in row[2] for row in children), "The app must not run the bundled agent"
        else:
            assert any("proot" in row[2] for row in children), "The app must run its own PRoot process"
            assert not any(row.split()[-1] == "com.termux" for row in rows), "Termux must remain stopped"
        (output / "result.json").write_text(json.dumps({
            "passed": True, "token": token, "appPid": app_pid, "appChildren": children,
            "backend": args.backend,
            "checks": ["real reply", "Linux shell tools", "history after app restart"] +
                      (["package installation", "app-owned PRoot", "Termux stopped"] if args.backend == "embedded" else ["no bundled agent"]),
        }, indent=2) + "\n", encoding="utf-8")
        print(output)
        print("PASS. Chat, Linux shell tools, and history after app restart.")
    finally:
        shell("rm", "-f", remote)


if __name__ == "__main__":
    main()
