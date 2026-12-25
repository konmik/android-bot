import argparse
import json
import os
from pathlib import Path
import shlex
import statistics
import subprocess
import time


def adb(arguments, *command, binary=False):
    executable = arguments.adb or str(Path(os.environ["LOCALAPPDATA"]) / "Android/Sdk/platform-tools/adb.exe")
    result = subprocess.run([executable, "-s", arguments.serial, *command], capture_output=True, text=not binary, check=True)
    return result.stdout


def runtime(arguments):
    adb(arguments, "shell", "am", "start", "-W", "-n", arguments.package + "/com.zoffl.android.bot.MainActivity")
    deadline = time.monotonic() + 90
    while True:
        app_pids = adb(arguments, "shell", "pidof", arguments.package).split()
        processes = [line.split() for line in adb(arguments, "shell", "ps", "-A", "-o", "PID,PPID,NAME").splitlines()[1:]]
        children = [row[0] for row in processes if row[1] in app_pids and row[2] == "libproot_exec.so"]
        if children:
            break
        if time.monotonic() >= deadline:
            raise RuntimeError("The app did not launch its runtime.")
        time.sleep(0.2)
    pid = children[0]
    prefix = ["exec-out", "run-as", arguments.package]
    command = adb(arguments, *prefix, "cat", f"/proc/{pid}/cmdline", binary=True).decode().strip("\0").split("\0")
    command[0] = adb(arguments, *prefix, "readlink", f"/proc/{pid}/exe").strip()
    environment = adb(arguments, *prefix, "cat", f"/proc/{pid}/environ", binary=True).decode().strip("\0").split("\0")
    node = command.index("/usr/local/bin/node")
    configuration = {"arguments": command[node + 1:], "runs": arguments.runs, "verifyChat": arguments.verify_chat}
    root_index = command.index("-r") + 1
    profile = {"root": command[root_index], "arguments": configuration["arguments"]}
    if arguments.save_runtime_profile:
        arguments.save_runtime_profile.parent.mkdir(parents=True, exist_ok=True)
        arguments.save_runtime_profile.write_text(json.dumps(profile, indent=2), encoding="utf-8")
    if arguments.runtime_profile:
        profile = json.loads(arguments.runtime_profile.read_text(encoding="utf-8"))
        allowed = f"/data/user/0/{arguments.package}/files/linux/environments/"
        if not profile["root"].startswith(allowed) or "/.." in profile["root"]:
            raise RuntimeError("Runtime profile is outside this app's environments.")
        command[root_index] = profile["root"]
        configuration["arguments"] = profile["arguments"]
    if arguments.cpu_profile:
        configuration["arguments"] = ["--cpu-prof", "--cpu-prof-dir=/tmp", *configuration["arguments"]]
    remote = "files/linux/data/tmp/startup-benchmark.mjs"
    executable = arguments.adb or str(Path(os.environ["LOCALAPPDATA"]) / "Android/Sdk/platform-tools/adb.exe")
    subprocess.run([executable, "-s", arguments.serial, "shell", "-T", "run-as", arguments.package, "sh", "-c", shlex.quote("cat > " + remote)], input=Path(__file__).with_suffix(".mjs").read_bytes(), capture_output=True, check=True)
    adb(arguments, "shell", "am", "force-stop", arguments.package)
    launcher = command[:node]
    if arguments.bundle_directory:
        overlay = "files/linux/data/tmp/startup-bundle-overlay"
        adb(arguments, "shell", "run-as", arguments.package, "mkdir", "-p", overlay)
        for name in [".agents", "extensions", "workspace", "node_modules"]:
            adb(arguments, "shell", "run-as", arguments.package, "ln", "-sfn", "/opt/com.zoffl.android.bot-base/" + name, overlay + "/" + name)
        for local in sorted(arguments.bundle_directory.iterdir()):
            if not local.is_file() or local.suffix not in [".mjs", ".wasm"]:
                continue
            name = local.name
            target = overlay + "/" + name
            transfer = "/data/local/tmp/com.zoffl.android.bot-startup-" + name
            adb(arguments, "push", str(local), transfer)
            adb(arguments, "shell", "run-as", arguments.package, "cp", transfer, target)
            adb(arguments, "shell", "rm", transfer)
            size = adb(arguments, "shell", "run-as", arguments.package, "stat", "-c", "%s", target).strip()
            if int(size) != local.stat().st_size:
                raise RuntimeError("The benchmark bundle transfer was incomplete.")
        launcher[1:1] = ["-b", command[root_index] + "/opt/com.zoffl.android.bot:/opt/com.zoffl.android.bot-base", "-b", f"/data/user/0/{arguments.package}/{overlay}:/opt/com.zoffl.android.bot"]
    driver = launcher + ["/usr/local/bin/node", "/tmp/startup-benchmark.mjs"]
    shell = "cd /data/user/0/" + arguments.package + " && exec /system/bin/env " + shlex.join(environment + ["/system/bin/setsid"] + driver)
    result = subprocess.run([executable, "-s", arguments.serial, "shell", "-T", "run-as", arguments.package, "sh", "-c", shlex.quote(shell)], input=json.dumps(configuration), capture_output=True, text=True, timeout=arguments.runs * 180)
    if not result.stdout.strip():
        raise RuntimeError("The startup benchmark produced no result.")
    data = json.loads(result.stdout.splitlines()[-1])
    if result.returncode and not data.get("failures"):
        raise RuntimeError("The startup benchmark process failed.")
    return data


def application(arguments):
    samples = []
    for trial in range(1, arguments.runs + 1):
        adb(arguments, "shell", "am", "force-stop", arguments.package)
        output = adb(arguments, "shell", "am", "start", "-W", "-n", arguments.package + "/com.zoffl.android.bot.MainActivity")
        fields = dict(line.split(": ", 1) for line in output.splitlines() if ": " in line)
        success = fields.get("Status") == "ok" and fields.get("LaunchState") == "COLD" and "TotalTime" in fields
        sample = {"trial": trial, "scenario": "app_first_frame", "success": success}
        if success:
            sample["elapsedMs"] = int(fields["TotalTime"])
        else:
            sample["error"] = fields.get("Status", "Missing launch result.")
        samples.append(sample)
    return {"samples": samples, "failures": sum(not sample["success"] for sample in samples)}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", required=True)
    parser.add_argument("--adb")
    parser.add_argument("--package", default="com.zoffl.android.bot")
    parser.add_argument("--runs", type=int, default=20)
    parser.add_argument("--scenario", choices=["app", "runtime"], required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--runtime-profile", type=Path)
    parser.add_argument("--save-runtime-profile", type=Path)
    parser.add_argument("--verify-chat", action="store_true")
    parser.add_argument("--cpu-profile", action="store_true")
    parser.add_argument("--bundle-directory", type=Path)
    arguments = parser.parse_args()
    if arguments.runs < 1:
        parser.error("--runs must be positive")
    data = runtime(arguments) if arguments.scenario == "runtime" else application(arguments)
    data["profiled"] = arguments.cpu_profile
    data["bundleOverlay"] = arguments.bundle_directory is not None
    data["summary"] = {}
    for scenario in sorted({sample["scenario"] for sample in data["samples"] if sample["success"]}):
        values = [sample["elapsedMs"] for sample in data["samples"] if sample["success"] and sample["scenario"] == scenario]
        data["summary"][scenario] = {"runs": len(values), "medianMs": statistics.median(values), "minMs": min(values), "maxMs": max(values)}
    arguments.output.parent.mkdir(parents=True, exist_ok=True)
    arguments.output.write_text(json.dumps(data, indent=2), encoding="utf-8")
    print(json.dumps({"summary": data["summary"], "failures": data["failures"]}, indent=2))
    if data["failures"]:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
