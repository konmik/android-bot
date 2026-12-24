---
name: device-control
description: Control Android apps and system screens on a virtual screen or the main screen using `scripts/control.mjs` to list apps, launch intents, inspect screenshots, tap, swipe, type, and batch actions.
---

Run `scripts/control.mjs` through bash for app lookup, screen actions, and screenshots (run `scripts/control.mjs --help` for full usage). `screenshot` and `batch` automatically attach the PNG screenshot image directly to the command output, so no separate image file read is needed. Coordinates are pixels in the latest screenshot for this session.

## Virtual screen vs. main screen

- `intent` launches apps on a virtual screen by default in all chats. Later commands in the turn target that virtual screen automatically.
- Bots and scheduled tasks always run on a virtual screen. Launch the target app with `intent` before taking screenshots or sending input.
- In Open Chat, pass `--main-screen` on `intent` (or `"mainScreen": true` in a `batch` intent action) only when the user explicitly asks to open an app on the main screen.
- Virtual screen control supports `press back`. `home`, `recents`, `notifications`, and `quick-settings` are only available on the main screen.
- If the user opens the controlled app from recent apps, it moves to the main screen and commands return `user_takeover`. Stop device actions and report the takeover.

## Actions and batching

- Look up installed apps with `scripts/control.mjs apps [--query TEXT]` to find package names and launcher components.
- Batch predictable actions (such as `tap`, `type`, and `editor-action`) with `scripts/control.mjs batch '<JSON_ARRAY>'`. A batch stops at the first failure, waits for idle, and captures one final screenshot by default. Pass `--no-wait` to skip the trailing idle wait or `--no-screenshot` to omit the final screenshot.
- Tap an input field to focus it before `type` or `editor-action`.
- Leave apps and tabs open unless the user asks to close them.
- After controlling the main screen, return to the bot app with `scripts/control.mjs intent --main-screen --component com.zoffl.android.bot/com.zoffl.android.bot.MainActivity`. After virtual screen control, finish without opening the bot app.

## Errors and control lease

- Only one conversation can hold device control at a time. A `busy` error means another conversation or command owns it.
- Control releases automatically when the turn ends or stops. Use `scripts/control.mjs status` or `scripts/control.mjs release` only when you need status or an explicit mid-turn release.
- If a command returns `adb_disconnected` or `disconnected`, stop without changing the main screen and tell the user to connect Android debugging in Settings.
