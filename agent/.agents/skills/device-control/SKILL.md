---
name: device-control
description: Control Android apps and system screens with the phone CLI.
---

Paths are relative to the agent folder, three levels above this skill directory. Resolve them from that folder when setting variables in each shell call:

```sh
phone=.agents/skills/device-control/scripts/phone.mjs
```

Run `$phone --help` for commands and options. Responses are JSON. Check `ok` before continuing. Failed commands exit nonzero.

Use accessibility through `$phone` as the primary way to observe and control apps. Use ADB as a backup when accessibility cannot perform the required action or expose the required information. Hidden display creation requires ADB even though later app interactions use accessibility. `connected` in `$phone status` reports accessibility access. `adbConnected` reports the separate ADB helper connection. Accessibility can work while ADB is disconnected.

Start with `$phone status` and `$phone screen`. Screen observations are compact accessibility trees by default. Use `$phone find --text 'More'` for a targeted query. Use element references from the latest observation. Refresh the observation after a stale reference error. Ambiguous selectors return matches. Choose a specific reference before acting.

Text, description, and resource ID selectors match the complete value exactly. Observations mark shortened fields in `clipped`. Use references for shortened labels.

Examples:

```sh
$phone click --text 'More'
$phone wait --text 'Settings' --timeout-ms 5000
$phone click --ref e2
$phone type 'hello' --resource-id 'app.package:id/input'
$phone editor-action --resource-id 'app.package:id/input'
$phone scroll bottom --max-scrolls 50 --timeout-ms 60000
$phone scroll --until-text 'Continue'
$phone press back
$phone intent --action android.intent.action.VIEW --data 'https://example.com'
$phone intent --package com.android.settings --hidden
$phone wait idle --quiet-ms 500 --timeout-ms 5000
```

For a hidden task, launch with `$phone intent --hidden` before observing or acting on the target app. Hidden launch requires accessibility access and an authorized Android debugging connection. MyBot restores its saved connection after restarting. Later commands in the conversation target that hidden display automatically. Continue only after the launch response has `ok: true` and `hidden: true`.

If hidden launch returns `adb_disconnected`, release control and report that Android debugging must be connected in MyBot Settings. Preserve the user's current screen and wait for the connection before retrying with `--hidden`. A visible launch requires the user's explicit permission. Do not remove `--hidden`, use a visible intent, or switch to the main display to finish a hidden task.

Selecting the app in recent apps moves it to the main screen. A `user_takeover` error means the user owns the app. Stop device actions and report that the user took over. Hidden control supports Back. Home, recent apps, notifications, and quick settings are unavailable while controlling a hidden display.

An element wait confirms that the requested accessible element appeared. Idle means that relevant accessibility events stopped for the quiet period. Animations can continue while accessibility is idle. Idle does not confirm that a menu opened or content finished loading.

Use `$phone screen --bounds` when coordinates are needed. `$phone tap 200 400`, `$phone long-press 200 400`, and `$phone swipe 200 800 200 300` use screen coordinates. Prefer element actions when the accessible tree describes the control.

Use `$phone screen --since SNAPSHOT` to request changes from an earlier observation. Use the snapshot ID returned by `$phone screen`.

After navigation, observe again until the requested content or control appears. The initial tree can contain only app controls while content loads. Confirm the requested result from visible content before reporting completion.

Use `$phone screenshot` when accessible elements do not describe the screen. Read the returned image path with an image-capable read tool before choosing coordinates. Images may be smaller than the screen. Multiply image coordinates by the returned `scaleX` and `scaleY` for screen coordinates used by tap, long-press, and swipe. Capture can fail when Android blocks it. If reading fails, obtain a usable observation before continuing.

After visible control, return to MyBot with `$phone intent --action android.intent.action.MAIN --component com.zoffl.mybot/.MainActivity`, then release control. After hidden control, release without opening MyBot. Leave opened apps and tabs open unless the user explicitly asks to close them.

Device control belongs to one conversation at a time. Its lease remains held until `$phone release`, the turn completes, or the conversation stops. A busy response means another conversation owns control.
