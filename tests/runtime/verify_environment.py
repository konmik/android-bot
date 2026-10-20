import argparse
from contextlib import closing
import json
from pathlib import Path
import re
import shlex
import sqlite3
import subprocess
import tempfile
import time
import uuid
import xml.etree.ElementTree as ET


OPTIONAL_COMMANDS = ("curl", "python", "python3", "pnpm", "fd", "tree", "npm", "npx", "yarn", "corepack")
FILE_COMMANDS = json.loads((Path(__file__).resolve().parents[2] / "scripts/runtime/file-tools.json").read_text())["commands"]


class EnvironmentVerification:
    def __init__(self, args):
        self.args = args
        self.adb = ["adb", "-s", args.device]
        name = self.command("emu", "avd", "name").decode().strip()
        assert args.device == "emulator-5554" and "personal" in name.lower(), "Only the named personal emulator may be used"
        assert re.fullmatch(r"[a-zA-Z][a-zA-Z0-9_.]+", args.package), "Invalid application ID"
        self.output = Path(__file__).resolve().parents[2] / "androidApp/build/reports/environment" / uuid.uuid4().hex
        self.output.mkdir(parents=True)
        self.remote = "/sdcard/mybot-environment-" + self.output.name + ".xml"
        self.token = "ENV_" + uuid.uuid4().hex[:12].upper()
        self.marker = self.token + "_FILE"
        self.marker_name = "verify-" + self.token.lower() + ".txt"
        self.checks = []
        self.uid = self.shell("run-as", args.package, "id", "-u")

    def command(self, *command, timeout=30):
        result = subprocess.run(self.adb + list(command), stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout)
        if result.returncode:
            raise RuntimeError("Device command failed: " + " ".join(command[:3]))
        return result.stdout

    def shell(self, *command, record=True):
        if record:
            with (self.output / "actions.jsonl").open("a", encoding="utf-8") as stream:
                stream.write(json.dumps({"command": list(command)}) + "\n")
        return self.command("shell", shlex.join(command)).decode("utf-8").strip()

    def private(self, *command):
        return self.shell("run-as", self.args.package, *command)

    def snapshot(self, label):
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            try:
                dumped = self.shell("uiautomator", "dump", self.remote)
                if "UI hierchary dumped to" not in dumped:
                    time.sleep(0.3)
                    continue
                source = self.shell("cat", self.remote, record=False)
                tree = ET.fromstring(source)
                if not list(tree.iter("node")):
                    continue
                saved = ET.fromstring(source)
                for node in saved.iter("node"):
                    if node.get("class") == "android.widget.EditText" or node.get("password") == "true":
                        node.set("text", "[redacted]")
                (self.output / (label + ".xml")).write_text(ET.tostring(saved, encoding="unicode"), encoding="utf-8")
                field = self.editor(tree)
                if self.is_chat(tree) and field is not None and not field.get("text") and not any(node.get("password") == "true" for node in tree.iter("node")):
                    (self.output / (label + ".png")).write_bytes(self.command("exec-out", "screencap", "-p"))
                return tree
            except (RuntimeError, ET.ParseError, subprocess.TimeoutExpired):
                time.sleep(0.3)
        raise AssertionError("The app must expose a fresh accessibility hierarchy")

    @staticmethod
    def editor(tree):
        return next((node for node in tree.iter("node") if node.get("class") == "android.widget.EditText"), None)

    @staticmethod
    def is_chat(tree):
        return any(node.get("content-desc") == "Send" for node in tree.iter("node"))

    def idle(self, tree):
        field = self.editor(tree)
        return self.is_chat(tree) and field is not None and field.get("enabled") == "true" and not any(
            node.get("content-desc", "").startswith("Pi status:") for node in tree.iter("node")
        )

    @staticmethod
    def texts(tree):
        return [node.get("text", "").strip() for node in tree.iter("node") if node.get("class") != "android.widget.EditText"]

    def wait_for(self, predicate, label, timeout=90):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            tree = self.snapshot(label)
            if predicate(tree):
                return tree
            time.sleep(0.4)
        raise AssertionError("Timed out waiting for " + label)

    def tap(self, node):
        bounds = list(map(int, re.findall(r"\d+", node.get("bounds", ""))))
        assert len(bounds) == 4, "An accessible control must have bounds"
        left, top, right, bottom = bounds
        self.shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))

    def open_chat(self):
        self.shell("am", "start", "-n", self.args.package + "/com.zoffl.mybot.MainActivity")
        tree = self.wait_for(lambda current: self.is_chat(current) or any(
            node.get("text") == "Open chat" for node in current.iter("node")), "opened", 120)
        if not self.is_chat(tree):
            self.tap(next(node for node in tree.iter("node") if node.get("text") == "Open chat"))
        tree = self.wait_for(self.idle, "ready", 120)
        assert not self.editor(tree).get("text"), "An existing draft must be preserved"
        return tree

    def prompt(self, message, expected, label):
        assert re.fullmatch(r"[A-Za-z0-9 ,.:/_-]+", message), "The prompt must be safe for Android text input"
        tree = self.snapshot(label + "-before")
        assert self.idle(tree) and not self.editor(tree).get("text"), "An existing draft or active reply must be preserved"
        self.tap(self.editor(tree))
        for offset in range(0, len(message), 32):
            self.shell("input", "text", message[offset:offset + 32].replace(" ", "%s"))
            time.sleep(0.2)
        tree = self.snapshot(label + "-typed")
        assert self.editor(tree).get("text") == message, "Android must enter the exact prompt"
        self.tap(next(node for node in tree.iter("node") if node.get("content-desc") == "Send"))
        return self.wait_for(lambda current: self.idle(current) and expected in self.texts(current), label + "-reply")

    def processes(self):
        rows = []
        for line in self.shell("ps", "-A", "-o", "UID,PID,PPID,NAME").splitlines()[1:]:
            values = line.split(maxsplit=3)
            if len(values) == 4:
                rows.append(dict(zip(("uid", "pid", "parent", "name"), values)))
        assert not any(row["name"].startswith("com.termux") for row in rows), "Termux must remain stopped"
        return rows

    def runtime(self):
        rows = self.processes()
        own = [row for row in rows if row["uid"] == self.uid]
        assert any("proot" in row["name"] for row in own), "The application UID must own PRoot"
        assert any("node" in row["name"] for row in own), "The application UID must own Linux Node"
        proot = next(row for row in own if "proot" in row["name"])
        argv = self.command("exec-out", "run-as", self.args.package, "cat", "/proc/" + proot["pid"] + "/cmdline").decode().split("\0")
        assert "-r" in argv, "PRoot must select the packaged root filesystem"
        rootfs = argv[argv.index("-r") + 1]
        assert "/files/linux/environments/" in rootfs and not rootfs.endswith(".installing"), "The runtime must use a completed packaged environment"
        self.private("test", "-f", rootfs + "/opt/pi/packages/coding-agent/src/experimental/durable/runtime.ts")
        worker = self.private("cat", rootfs + "/opt/mybot/worker.mjs")
        assert "openDurable" in worker and "experimental/durable/runtime.ts" in worker, "The packaged worker must load genuine Pi Durable"
        for directory in ("usr/local/bin", "usr/bin", "bin"):
            entries = set(self.private("ls", "-1", rootfs + "/" + directory).splitlines())
            assert not entries.intersection(OPTIONAL_COMMANDS), "Optional commands must not be present in the runtime PATH"
        self.file_tools(argv)
        (self.output / "processes.json").write_text(json.dumps(own, indent=2) + "\n", encoding="utf-8")
        self.checks.extend(["app UID owns PRoot and Linux Node", "packaged environment", "optional commands absent", "Termux stopped"])

    def file_tools(self, argv):
        native = argv[0].rsplit("/", 1)[0]
        cache = self.private("pwd") + "/cache"
        command = ["run-as", self.args.package, "env", "LD_LIBRARY_PATH=" + native,
                   "PROOT_LOADER=" + native + "/libproot_loader.so", "PROOT_LOADER_32=" + native + "/libproot_loader32.so",
                   "PROOT_TMP_DIR=" + cache, "/system/bin/sh", "-c", 'exec "$@"', "sh"] + argv[:argv.index("/usr/bin/env")] + [
                       "/usr/bin/env", "-i", "HOME=/root", "PATH=/usr/local/bin:/usr/bin:/bin", "TMPDIR=/tmp",
                       "LANG=C.UTF-8", "SHELL=/bin/bash", "/bin/bash", "-s", "--", *FILE_COMMANDS,
                   ]
        script = Path(__file__).with_name("file_tools.sh").read_bytes()
        result = subprocess.run(self.adb + ["shell", "-T", shlex.join(command)], input=script,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=120)
        output = result.stdout.decode("utf-8") + result.stderr.decode("utf-8")
        (self.output / "file-tools.txt").write_text(output, encoding="utf-8")
        assert result.returncode == 0, "Bundled file and text operations failed: " + output
        assert "FILE_TOOLS_OK" in output, "The bundled commands must finish the file and text workflow"
        self.checks.append("bundled file and text commands")

    def marker_contents(self):
        return self.private("cat", "files/linux/data/workspace/" + self.marker_name)

    def sqlite_proof(self):
        databases = self.private("find", "files/linux/data/sessions", "-type", "f", "-name", "session.sqlite").splitlines()
        assert databases, "Durable must create a SQLite session"
        for index, source in enumerate(databases):
            with tempfile.TemporaryDirectory() as temporary:
                local = Path(temporary) / "session.sqlite"
                local.write_bytes(self.command("exec-out", "run-as", self.args.package, "cat", source))
                if self.private("sh", "-c", "test ! -f " + shlex.quote(source + "-wal") + " || printf exists"):
                    Path(str(local) + "-wal").write_bytes(self.command("exec-out", "run-as", self.args.package, "cat", source + "-wal"))
                with closing(sqlite3.connect(local)) as connection:
                    assert connection.execute("PRAGMA integrity_check").fetchone()[0] == "ok", "The SQLite session must be valid"
                    tables = [row[0] for row in connection.execute("SELECT name FROM sqlite_master WHERE type = 'table'")]
                    found = any(self.token in str(row) for table in tables for row in connection.execute('SELECT * FROM "' + table.replace('"', '""') + '"'))
                    if found:
                        destination = self.output / ("durable-session-" + str(index) + ".sqlite")
                        target = sqlite3.connect(destination)
                        try:
                            connection.backup(target)
                        finally:
                            target.close()
                        (self.output / "sqlite.json").write_text(json.dumps({"source": source, "tables": tables, "tokenFound": True}, indent=2) + "\n", encoding="utf-8")
                        self.checks.append("conversation persisted in valid SQLite")
                        return
        raise AssertionError("The genuine Durable SQLite session must contain the unique chat token")

    def run(self):
        result = {"passed": False, "package": self.args.package, "token": self.token, "checks": self.checks}
        try:
            self.processes()
            if self.args.expect_fresh:
                existing = self.private("sh", "-c", "test ! -d files/linux/environments || find files/linux/environments -mindepth 1 -maxdepth 1")
                assert not existing, "Fresh verification requires no installed packaged environment"
                trial = self.private("sh", "-c", "test ! -d files/linux/rootfs || printf exists")
                assert not trial, "Fresh verification must not reuse a provisioned trial root filesystem"
                self.checks.append("no pre-provisioned root filesystem")
            self.open_chat()
            self.runtime()
            self.checks.append("worker startup")
            if self.args.skip_provider:
                result["mode"] = "startup only"
            else:
                self.prompt("Reply with only " + self.token, self.token, "chat")
                self.checks.append("real assistant reply")
                message = (
                    "Use Shell to verify Node reports linux and Bash runs. Check command -v for rg git file patch jq zip unzip and require all present. "
                    "Check command -v for curl python python3 pnpm fd tree npm npx yarn corepack and require all absent. "
                    "Do not install anything. Write " + self.marker + " to /workspace/" + self.marker_name + ". "
                    "Only if every check passes reply with only " + self.token + "_TOOLS_OK. Otherwise explain the failure."
                )
                self.prompt(message, self.token + "_TOOLS_OK", "tools")
                assert self.marker_contents() == self.marker, "The shell must create the exact workspace marker"
                self.checks.append("Linux Node and Bash tools created workspace file")
                self.shell("am", "force-stop", self.args.package)
                deadline = time.monotonic() + 15
                while True:
                    remaining = [row for row in self.processes() if row["uid"] == self.uid and any(name in row["name"] for name in ("proot", "node"))]
                    if not remaining:
                        break
                    assert time.monotonic() < deadline, "Stopping the app must not leak PRoot or Node workers"
                    time.sleep(0.5)
                self.checks.append("no runtime processes after app stop")
                self.sqlite_proof()
                assert self.marker_contents() == self.marker, "The workspace marker must persist after app stop"
                tree = self.open_chat()
                if self.token + "_TOOLS_OK" not in self.texts(tree):
                    self.shell("input", "swipe", "540", "1800", "540", "800", "300")
                    tree = self.snapshot("restored-conversation")
                assert self.token + "_TOOLS_OK" in self.texts(tree), "The previous assistant response must survive app restart"
                self.prompt("Read /workspace/" + self.marker_name + " with Shell and reply with only its contents.", self.marker, "restored-file")
                self.checks.extend(["conversation restored after restart", "workspace file read by agent after restart"])
            result["passed"] = True
        except Exception as error:
            result["error"] = str(error)
            raise
        finally:
            (self.output / "result.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
            try:
                self.shell("rm", "-f", self.remote)
            except Exception:
                pass
            print(self.output)
        print("PASS. " + ", ".join(self.checks) + ".")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--device", required=True)
    parser.add_argument("--package", default="com.zoffl.mybot")
    parser.add_argument("--skip-provider", action="store_true")
    parser.add_argument("--expect-fresh", action="store_true")
    EnvironmentVerification(parser.parse_args()).run()


if __name__ == "__main__":
    main()
