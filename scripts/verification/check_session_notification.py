import argparse
import re
import subprocess
import time


def main():
    parser = argparse.ArgumentParser(description="Verify session notification visibility and idle text on an emulator.")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd", required=True)
    parser.add_argument("--app", choices=("androidapp", "rewrite"), default="androidapp")
    parser.add_argument("--adb", default="adb")
    arguments = parser.parse_args()
    package, activity, channel, service, process_name = {
        "androidapp": (
            "com.zoffl.mybot", "com.zoffl.mybot.MainActivity", "session", "SessionService", "com.zoffl.mybot",
        ),
        "rewrite": (
            "com.zoffl.mybot.rewrite", "com.zoffl.mybot.app.MainActivity", "pi_process", "PiProcessService", "com.zoffl.mybot.rewrite:pi",
        ),
    }[arguments.app]

    def adb(*command):
        result = subprocess.run(
            [arguments.adb, "-s", arguments.serial, *command],
            check=True,
            capture_output=True,
            text=True,
            timeout=30,
        )
        return result.stdout.strip()

    avd = adb("emu", "avd", "name").splitlines()[0].strip()
    if avd != arguments.avd:
        raise RuntimeError(f"Expected emulator {arguments.avd}, found {avd}.")

    def notification_record():
        notifications = adb("shell", "dumpsys", "notification", "--noredact")
        active = notifications.split("Notification List:", 1)[1].split("Snoozed notifications:", 1)[0]
        records = re.split(r"(?m)(?=^[ \t]*NotificationRecord\()", active)
        for record in records:
            lines = record.splitlines()
            if lines and re.search(
                rf"NotificationRecord\(.*\bpkg={re.escape(package)}\s.*\bid=1\s.*Notification\(channel={re.escape(channel)}\b",
                lines[0],
            ):
                return record
        return None

    def service_record():
        services = adb("shell", "dumpsys", "activity", "services", package)
        records = re.split(r"(?m)(?=^[ \t]*\* ServiceRecord\{)", services)
        for record in records:
            lines = record.splitlines()
            if lines and re.search(rf"\.{re.escape(service)}\b", lines[0]):
                return record
        return None

    def require_visibility(expected):
        actual = notification_record() is not None
        if actual != expected:
            raise AssertionError(f"Expected notification visible={expected}, found {actual}.")
        record = service_record()
        if record is None:
            raise AssertionError("The session service is not running.")
        foreground = "isForeground=true" in record
        if foreground != expected:
            raise AssertionError(f"Expected foreground-service mode={expected}, found {foreground}.")

    def wait_for_visibility(expected):
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            record = service_record()
            if record is not None and (notification_record() is not None) == expected and ("isForeground=true" in record) == expected:
                return
            time.sleep(0.5)
        require_visibility(expected)

    def require_idle_text():
        record = notification_record()
        text = re.search(r"android.text=String \((.*)\)", record or "")
        if text is None or "idle" not in text.group(1).lower():
            raise AssertionError(f"Expected idle notification text, found {text.group(1) if text else 'no text'}.")

    def open_app():
        adb("shell", "am", "start", "-W", "-n", f"{package}/{activity}")
        wait_for_visibility(False)

    open_app()
    process = adb("shell", "pidof", process_name)
    print(f"PASS {arguments.app} notification hidden and service outside foreground mode while app is visible", flush=True)

    started = time.monotonic()
    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    wait_for_visibility(True)
    require_idle_text()
    print(f"PASS {arguments.app} background idle notification describes inactivity", flush=True)
    while time.monotonic() - started < 290:
        require_visibility(True)
        require_idle_text()
        time.sleep(5)
    require_visibility(True)
    print(f"PASS {arguments.app} notification remains visible before five idle background minutes", flush=True)

    deadline = started + 310
    while notification_record() is not None and time.monotonic() < deadline:
        time.sleep(0.5)
    require_visibility(False)
    if time.monotonic() - started < 300:
        raise AssertionError("The notification disappeared before five background minutes elapsed.")
    if adb("shell", "pidof", process_name) != process:
        raise AssertionError("The service process stopped or restarted while hiding its notification.")
    print(f"PASS {arguments.app} notification hidden after five idle background minutes with the service process retained", flush=True)

    open_app()
    print(f"PASS {arguments.app} returning to the app keeps its notification hidden", flush=True)
    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    wait_for_visibility(True)
    require_idle_text()
    open_app()
    print(f"PASS {arguments.app} another background grace begins and foreground return removes the notification immediately", flush=True)


if __name__ == "__main__":
    main()
