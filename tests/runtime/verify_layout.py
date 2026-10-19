import argparse
import json
from pathlib import Path, PurePosixPath
import subprocess


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--device", default="emulator-5554")
    args = parser.parse_args()
    adb = ["adb", "-s", args.device]
    package = "com.zoffl.mybot"

    def shell(*command):
        return subprocess.check_output(adb + ["shell", *command], text=True, timeout=20).strip()

    def private(*command):
        return shell("run-as", package, *command)

    app_pid = shell("pidof", package)
    rows = shell("ps", "-A", "-o", "PID,PPID,NAME").splitlines()[1:]
    children = [row.split()[0] for row in rows if row.split()[1:] == [app_pid, "pi-rpc"]]
    assert len(children) == 1, "Expected one running Pi process"
    pid = children[0]
    raw = subprocess.check_output(adb + ["exec-out", "run-as", package, "cat", f"/proc/{pid}/environ"], timeout=20)
    environment = dict(entry.split("=", 1) for entry in raw.decode().split("\0") if "=" in entry)
    home = environment["HOME"]
    expected = {
        "PI_CODING_AGENT_DIR": home + "/pi/agent",
        "PI_PACKAGE_DIR": home + "/pi/runtime",
        "SHELL": home + "/tools/bin/bash",
        "NODE_EXTRA_CA_CERTS": home + "/tools/node/cert.pem",
    }
    for name, value in expected.items():
        assert environment.get(name) == value, f"Unexpected {name}"
    assert home + "/tools/bin" in environment["PATH"].split(":")
    cwd = private("readlink", f"/proc/{pid}/cwd")
    cwd_identity = private("stat", "-c", "%d:%i", cwd)
    workspace_identity = private("stat", "-c", "%d:%i", home + "/workspace")
    if cwd_identity != workspace_identity:
        assert private("stat", "-c", "%d:%i", str(PurePosixPath(cwd).parent)) == private(
            "stat", "-c", "%d:%i", home + "/projects")
    for name in ("pi/agent", "pi/sessions", "pi/runtime", "tools/bin", "workspace"):
        private("test", "-d", home + "/" + name)
    native = environment["LD_LIBRARY_PATH"]
    for name in ("bash", "node"):
        assert private("readlink", home + "/tools/bin/" + name) == native + "/lib" + name + "_exec.so"
    private("test", "-s", expected["NODE_EXTRA_CA_CERTS"])
    report = {"app_pid": app_pid, "pi_pid": pid, "cwd": cwd, "paths": expected}
    reports = Path(__file__).resolve().parents[2] / "androidApp/build/reports/runtime-layout"
    reports.mkdir(parents=True, exist_ok=True)
    (reports / "result.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    print("PASS. Pi state, runtime, tools, and working directory use their dedicated folders.")


if __name__ == "__main__":
    main()
