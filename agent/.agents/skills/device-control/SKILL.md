---
name: device-control
description: Control Android apps and system screens with screenshots and the phone tool.
---

Use the phone model tool to observe and control apps. It returns the screenshot directly. Coordinates refer to pixels in the last screenshot returned by that tool. Android maps coordinates to the display. Screenshots preserve aspect ratio and have a short side of at most 720 pixels. Smaller screens keep their original size.

Open the target app with an intent before the first screenshot in a bot or scheduled task. Batch predictable actions such as tap, type, and editor-action. A batch stops at the first failure. It waits for local idle and returns one final screenshot by default. Observe after navigation before choosing new coordinates. Use swipes to scroll. Accessibility queries and selectors are disabled. Type and editor-action operate on the focused field, so tap that field first.

The phone tool retains the last successfully read screenshot for the conversation. A failed image read leaves the previous screenshot selected. Capture again after a stale screenshot or geometry error. Only the newest phone screenshot is sent in later model requests. User images and tool text remain available.

Resolve relative paths from this skill's directory. Use absolute paths in shell calls. For CLI operations, run `scripts/phone.mjs --help`. Responses are JSON. Check `ok` before continuing. CLI coordinates use the latest screenshot captured for the conversation. An optional screenshot ID selects a specific capture. Use the model tool for image delivery instead of a separate image read.

Bots and scheduled tasks open apps with an intent action. Hidden routing is automatic. In other conversations, request hidden control with `hidden: true`. Device control requires an authorized Android debugging connection. Later commands target the selected app. Continue only after a successful launch. If launch returns `adb_disconnected` or `disconnected`, release control and report that Android debugging must be connected in the app's Settings. Preserve the current screen. A visible launch requires the user's explicit permission.

Selecting the app in recent apps moves it to the main screen. A `user_takeover` error means the user owns the app. Stop device actions and report the takeover. Hidden control supports Back. Home, recent apps, notifications, and quick settings are unavailable on a hidden display.

Idle means the captured screen stopped changing for the quiet period. Confirm the requested result from the returned image. After visible control, return to the app with an intent for `com.zoffl.mybot/.MainActivity`, then release control. After hidden control, release without opening the app. Leave apps and tabs open unless the user asks to close them.

Device control belongs to one conversation at a time. Its lease remains held until release, turn completion, or conversation stop. A busy response means another conversation or command owns control.
