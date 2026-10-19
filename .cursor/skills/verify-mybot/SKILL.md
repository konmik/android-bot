---
name: verify-mybot
description: Verify Mybot's Android chat, notifications, tool grouping, Markdown, and web search through the running app. Use when changes need real device behavior and retained evidence.
---

# Verify Mybot

The primary surface is the Android Compose chat in `com.zoffl.mybot/.MainActivity`. Pi RPC and bundled Node/Bash are supporting surfaces, not substitutes for a UI journey. Read [the feature map](features/README.md) and the requested feature before driving.

## Launch

Run from the repository root in PowerShell. Require Java 21, Python, Node, pnpm, Android SDK tooling with `adb` on PATH, `local.properties` pointing to the SDK, and the local `.env` containing `DEEPSEEK_API_DEV_KEY`. The Gradle build prepares the pinned Node/Pi runtime and bundles the key; keep generated assets and APKs local. Do not print the key or capture process environments.

```powershell
.\gradlew.bat :androidApp:assembleDebug --console=plain
if ($LASTEXITCODE -ne 0) { throw 'Build failed' }
$verify = '.cursor/skills/verify-mybot/scripts/verify.py'
$run = python $verify launch
if ($LASTEXITCODE -ne 0) { throw 'Launch failed' }
```

The script discovers only already running emulators and attached authorized devices. With multiple devices, it selects a unique name containing `personal`, case insensitive; emulator names come from `emu avd name`, physical device names from Android settings and model. No available device or an ambiguous choice is an error. It never starts, creates, resets, or stops an emulator.

Launch checks the installed APK's SHA-256 against the build, installs with `adb install -r` only when needed and no app session is running, then opens the activity. A running session with a different APK fails rather than being replaced. Readiness requires `DeepSeek · Ready` and exactly one associated `pi-rpc` child. The app creates its own runtime, workspace, and session directories on first launch; no migrations or seed rows are needed. The first notification dialog is dismissed with its Deny button when present. Real replies require network access and valid DeepSeek authentication; the ready label alone does not validate credentials.

This uses a shared device and preserves its app data. Run one driver at a time. Do not clear data, uninstall, erase drafts, or start a second app instance for isolation. A populated composer is a failure. New verification messages remain in the current conversation. The app has no user-facing reset or conversation deletion control.

## Doctor

```powershell
python $verify doctor --run $run
```

This read-only check verifies the selected device, matching local/installed/launch APK hashes, the app PID, and exactly one Pi child PID. It prints no environment or credentials. Run it whenever behavior looks wrong. It checks runtime identity; a real successful reply proves provider authentication. Build failures, unavailable devices, APK mismatch, startup failure, and missing credentials are failures, not reasons to weaken a journey.

## Drive

```powershell
python $verify drive --run $run --feature chat
```

The helper reuses `tests/pi/verify_chat.py`, `verify_tools.py`, and `verify_notification.py`. Use `--feature tools` or `--feature notification` for those maps. Each subprocess command is recorded with a timestamp. UI taps resolve current accessibility bounds from text or widget class; there are no fixed screen coordinates.

For additional real prompts:

```powershell
python $verify prompt --run $run --text 'Reply with only VERIFICATION_OK' --expect '(?m)^VERIFICATION_OK$'
python $verify snapshot --run $run
```

Prompt driving captures the original screen, typed composer, Send action, and resulting UI. Supported prompt input is ASCII letters, numbers, spaces, and `. , : / _ -`. Use a fresh run for each manual prompt because its named artifacts are replaced. The expected regular expression is matched against the non-prompt UI text; anchor patterns with `(?m)` when matching one node's full text.

## Evidence

Each launch prints its unique directory under `androidApp/build/reports/verify-mybot/`. Keep that path in `$run`. Evidence includes launch identity, before/after XML and PNGs, command timestamps in `<feature>/actions.jsonl`, command output and exit status, and process identity before/after the journey. Chat also checks that its unique reply token exists in a real `files/pi-sessions/*.jsonl` file and saves the matching file paths. The existing harness reports under `androidApp/build/reports/pi-<feature>/`; the wrapper copies these files into the run directory.

Prove the real user entry path, the action, and the resulting state. Check side effects alongside the UI: chat session writes, Pi process continuity, foreground service state, notification records, or external Android activity as appropriate. A final screenshot alone is insufficient. Coverage applies only to the mapped entry points actually driven. Existing Compose instrumentation tests set screen state directly and are supplemental component evidence, not a live app proof. Existing RPC-only search checks are supplemental runtime evidence.

There is no verification dry-run or mock provider here: chat and search use live DeepSeek requests and write conversation files. Mock only at an existing production boundary. If adding a dry-run journey, observe file, network, and git effects rather than trusting its name. Evidence may contain existing conversation text; retain it locally and outside commits.

## Cleanup

Always use `try/finally` around driving:

```powershell
try {
    python $verify doctor --run $run
    if ($LASTEXITCODE -ne 0) { throw 'Doctor failed' }
    python $verify drive --run $run --feature chat
    if ($LASTEXITCODE -ne 0) { throw 'Journey failed' }
} finally {
    python $verify cleanup --run $run
}
Get-ChildItem $run -Recurse
```

Launch and drive failures also invoke cleanup. Cleanup removes only the run's device XML and newly created legacy harness XML. It stops the app only if it was absent before launch and still has the PID this run started; a pre-existing session remains running. It never stops the device, uninstalls the app, clears its data, or deletes evidence. Notification driving restores its permission and rotation/activity settings in its own `finally` block. Cleanup is repeatable and writes `cleanup.json`; verify the evidence still exists afterward. Persistent verification conversation entries are retained because selective deletion has no supported user path.

## Helpers

`scripts/verify.py` is executable with Python and supports the `launch`, `doctor`, `drive`, `prompt`, `snapshot`, and `cleanup` invocations above. `launch` selects the device automatically; every later invocation requires the exact printed `--run` directory. It uses only Python's standard library and the repo's existing ADB harnesses. No additional package installation is needed.

Use `/maintain-verification-skill` when the app changes to keep this map current.
