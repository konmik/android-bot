---
name: verify-app
description: Verify app chat, tool grouping, Markdown, web search, notifications, Android debugging, and settings through the running Android app with retained evidence.
---

# Verify the app

The primary surface is `com.zoffl.android.bot/.MainActivity`. Read [the feature map](features/README.md) and the requested feature before driving. RPC-only and Compose component tests supplement the real app journey.

## Launch

Run from the repository root in PowerShell. Require Java 21, Python, Node, pnpm, Android SDK tooling with `adb` on PATH, `local.properties` pointing to the SDK, and `.env` containing `MODEL_API_DEV_KEY`. The build bundles the development key into local assets. Keep assets, APKs, and evidence out of commits. Do not print credentials or process environments.

Use `pick-emulator` first and set `$device` to its verified ADB serial. Use only a device whose name contains `personal`. The helper refuses ambiguous selection and never starts, resets, or stops an emulator.

```powershell
.\gradlew.bat :androidApp:assembleDebug --console=plain
if ($LASTEXITCODE -ne 0) { throw 'Build failed' }
$verify = '.agents/skills/verify-app/scripts/verify.py'
$run = python $verify launch --serial $device
if ($LASTEXITCODE -ne 0) { throw 'Launch failed' }
```

Launch compares the installed and built APK hashes. It installs when the package is missing or differs and no app process is running. A running app with a different APK is an error. It opens Main, selects Open chat, and waits for an enabled composer and Send control with no Stop, Steer, Opening/Importing pill, or app status indicator. Idle chat has no Ready label. It verifies the app UID owns PRoot and exactly one Linux Node host. Conversation workers share that host.

Open chat requires a configured model, device control, screen unlock, a default web search engine, and the required app permissions (including POST_NOTIFICATIONS). Launch reports the setup actions visible on Main and saves `ready.xml` when setup blocks chat.

The app does not auto-prompt for permissions on launch; Grant permissions on Main initiates permission requests. Preserve existing app data and drafts. A populated composer is an error. Verification requests append to the selected real conversation. Clear in the chat top bar resets the active conversation and clears drafts; do not tap it on real history. Replies require working provider credentials and network access.

## Doctor

```powershell
python $verify doctor --run $run
```

This read-only check verifies matching local, installed, and launch APK hashes, the app PID, PRoot ownership, and the Linux Node host PID. It does not prove provider authentication. A successful real reply does that. Doctor before the first drive and after any unexpected result. A healthy process does not prove a usable UI; return to the known chat entry path before continuing.

## Drive

Keep one app instance and drive features serially. Each invocation performs its own doctor check.

```powershell
python $verify drive --run $run --feature chat
python $verify drive --run $run --feature tools
python $verify drive --run $run --feature markdown
python $verify drive --run $run --feature search
python $verify drive --run $run --feature device
python $verify drive --run $run --feature notification
python $verify drive --run $run --feature settings
```

Chat sends and recalls a unique token, backgrounds and reopens, verifies the `Report AI content` dialog opens and cancels cleanly, and checks persisted conversation data. Tools requires two successful Bash calls rendered as a collapsed `Run commands` group with count `2` and `Done`, expands the group and step details (`Arguments`, `Output`), and collapses it again. Markdown requests formatting with the link in its own final paragraph, checks non-prompt table cells, and opens its uniquely labeled Website link through the default Android browser. Search requires a `Run command` or `Run commands` tool row, a successful `search.mjs` tool result, and opening Source. Device opens Settings, Device control (`Keep virtual screen always on`), and Android debugging without tapping Start pairing. Notification tests foreground visibility (hidden while visible, foreground when backgrounded), draft retention across notification tap, rotation, double-Back (Chat to Main to background), activity recreation, and revoked-permission foreground survival on Main (`Grant permissions`), restoring its temporary settings. Settings checks `Providers and models` under Connections, scrolls to System (`App information`, `Analytics and crash reports`, `Data policy`, `Open-source licenses`), toggles and restores `Analytics and crash reports` across Settings reopen, and inspects `App information`.

Selectors come from fresh accessibility text, content descriptions, widget classes, and bounds. Send is an icon content description. Readiness means an enabled composer with Send present, no Stop/Steer control, no Opening/Importing pill, and no app status indicator. The helper scrolls toward the latest reply when a completed answer is below the viewport and retries `uiautomator dump` across window transitions.

For an additional real prompt or snapshot:

```powershell
python $verify prompt --run $run --text 'Reply with only VERIFICATION_OK' --expect '(?m)^VERIFICATION_OK$'
python $verify snapshot --run $run
```

Prompts accept ASCII letters, numbers, spaces, and `. , : / _ -`. Each manual prompt gets a unique evidence directory. Anchor expected node text with `(?m)`. Inspect formatting screenshots and external activity evidence; matching one response token does not prove every formatting or link behavior.

## Evidence

Launch prints its unique directory under `androidApp/build/reports/verify-app/`. Keep it in `$run`. Each drive writes a separate `<feature>-<id>/` directory, including its command journal, original and resulting XML/PNGs, prompt action records, result, and process identity. Repeated drives preserve earlier evidence. Manual prompts use `prompt-<id>/`. Launch identity stays in `launch.json` and `launch-ready.xml/png`.

Conversation storage is SQLite under `files/linux/data/sessions/<id>/experimental/durable-sessions/`. Chat, tools, Markdown, and search copy the matching session database and WAL into temporary local storage, check SQLite integrity, and retain a consistent `conversation.sqlite` backup. `session-proof.json` identifies the unique request and its bot reply. Tools and search also require successful tool results linked to their Bash calls within that request. The token appearing only in a user prompt is insufficient.

Link journeys retain the rendered link tap, external resumed activity, screenshot, and return to chat. Notification retains service and notification dumps. Device retains Settings and setup screenshots plus activity identity. Evidence may contain existing conversation text. Retain it locally and outside commits.

## Cleanup

Always use `try/finally` around the live pass:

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

Failed drives invoke cleanup too. Cleanup removes only the run's device XML. It stops the app only when this run started it and still owns its PID. A pre-existing app session stays running. It never stops the emulator, uninstalls, clears data, or deletes evidence. Notification restores permissions and rotation/activity settings even on failure, and removes only its own exact verification draft. Cleanup writes `cleanup.json`; check that the captured evidence still exists afterward.

A cleaned run cannot drive again. Launch a new run for a retry, preserving the failed run's evidence. Do not clear drafts or change credentials to obtain a pass. Report an unmet prerequisite or product failure.

## Helpers

`scripts/verify.py` runs with Python's standard library and ADB. Its commands are `launch --serial`, `doctor`, `drive --feature`, `prompt --text --expect`, `snapshot`, and `cleanup`. Every command except launch requires the exact printed `--run` directory. Only launch accepts the device selector. No additional packages are required.
