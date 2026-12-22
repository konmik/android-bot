---
name: device-control
description: Control Android apps and system screens on a virtual screen or the main screen using the Android device-control tool (`phone`) to launch apps, inspect screenshots, tap, swipe, and type.
---

Use the Android device-control tool (`phone`) for app lookup, screen actions, and screenshots. Coordinates are pixels in the latest screenshot returned by `phone`.

## Virtual screen vs. main screen

- Bots and scheduled tasks always run on a virtual screen. Launch the target app with an `intent` action before taking screenshots or sending input.
- In Open Chat, launch apps on a virtual screen by passing `hidden: true` on the `intent` action, and use `hidden: true` by default unless the user explicitly asks to open the app on the main screen. Later commands in the turn target that virtual screen automatically.
- Virtual screen control supports `back`. `home`, `recents`, `notifications`, and `quick-settings` are only available on the main screen.
- If the user opens the controlled app from recent apps, it moves to the main screen and commands return `user_takeover`. Stop device actions and report the takeover.

## Actions and batching

- Batch predictable actions (such as `tap`, `type`, and `editor-action`) in one `phone` call. A batch stops at the first failure, waits for idle, and returns one final screenshot by default.
- Tap an input field to focus it before `type` or `editor-action`.
- Leave apps and tabs open unless the user asks to close them.
- After controlling the main screen, return to the bot app with an `intent` for `com.zoffl.mybot/.MainActivity`. After virtual screen control, finish without opening the bot app.

## Errors and control lease

- Only one conversation can hold device control at a time. A `busy` error means another conversation or command owns it.
- Control releases automatically when the turn ends or stops. Use `scripts/control.mjs status` or `scripts/control.mjs release` only when you need status or an explicit mid-turn release (see `scripts/control.mjs --help`).
- If a command returns `adb_disconnected` or `disconnected`, stop without changing the main screen and tell the user to connect Android debugging in Settings.
