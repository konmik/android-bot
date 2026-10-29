# Background notification

The app keeps running in the background and its ongoing notification returns the user to the existing chat and draft.

## Sub-features

- Home and notification-tap return retain the draft and process.
- Back/reopen, rotation, and activity recreation retain the bot runtime.
- Denying notifications still leaves the foreground service running.

## How to get to it (user POV)

Open the app, type an unsent draft, and press Home. Expand Android notifications and tap the app's notification. Return through the launcher after Back, or rotate the device while using chat. Choose Deny on the notification permission prompt to exercise denial.

## Driving it with ADB

Preconditions: launch and doctor pass, the composer is empty, and no other driver is using the device. The test changes and restores device rotation, activity destruction, and notification permission settings.

- **Run journey.** Run `python $verify drive --run $run --feature notification`. It types `NotificationDraft`, backgrounds the app, opens notifications, resolves the notification by the configured app name, and taps it. Require the unchanged draft and bot runtime PID.
- **Lifecycle paths.** The same command drives rotation, three Back/reopen cycles, Home cycles, and activity destruction. It checks the foreground service and associated bot runtime PID throughout.
- **Denied permission.** It revokes notification permission, relaunches, and verifies the foreground service survives backgrounding. This ADB permission simulation supplements the user-facing Deny dialog; to prove that entry, capture an actual dialog and its Deny tap when it naturally appears.
- **Proof.** Require exit zero, the command journal, saved `*-services.txt` with `isForeground=true`, `*-notifications.txt` with the active app notification when allowed, and the final screenshot. Settings are restored by the harness even on failure.

## Gotchas

- Permission revocation can restart Android's app process; continuity is asserted within the allowed and denied phases separately.
- The app asks for notification permission once. A device that has already answered lacks the dialog precondition; record that entry as unavailable rather than clearing app data.
- This runs on a shared device. Avoid concurrent user interaction while the harness changes rotation or opens notifications.
