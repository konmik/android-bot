# Background notification

The app keeps running in the background (`SessionService`). Its ongoing notification is hidden while the app is visible, appears when backgrounded (`Idle` for a 5-minute grace period or `Working` while active work runs, plus `Stop` when device control is active), and returns the user to the existing chat and draft.

## Sub-features

- Visible app keeps `SessionService` non-foreground (`isForeground=false`) with no ongoing notification.
- Home and notification-tap return retain the draft and Node runtime PID.
- Double-Back (`Chat` -> `Main` still visible and non-foreground, then second Back to background entering foreground), rotation, and activity recreation retain the bot runtime.
- Revoking `POST_NOTIFICATIONS` blocks chat on Main (`Grant Permissions`), while `SessionService` still enters the foreground when backgrounded without showing a notification.

## How to get to it (user POV)

Open chat, type an unsent draft, and press Home. Expand Android notifications and tap the app's notification (`Idle` or `Working`). Return through the launcher after double-Back, or rotate the device while using chat. Standalone agent-sent alerts use the separate `user-notifications` channel (`notify-user` skill).

## Driving it with ADB

Preconditions: launch and doctor pass, the composer is empty, and no other driver is using the device. The test changes and restores device rotation, activity destruction, and notification permission settings.

- **Run journey.** Run `python $verify drive --run $run --feature notification`. It confirms `isForeground=false` while visible, types `NotificationDraft`, backgrounds the app, opens notifications, resolves the notification by the configured app name, and taps it. Require the unchanged draft and bot runtime PID.
- **Lifecycle paths.** The same command clears its draft (dismissing the keyboard only when `mInputShown=true`), drives rotation, three double-Back (`Chat` -> `Main` non-foreground -> background foreground) and Home cycles, and activity destruction. It checks the foreground service and associated bot runtime PID throughout.
- **Revoked permission.** It revokes `POST_NOTIFICATIONS`, opens Main to verify `Grant Permissions` blocks chat, waits for the restarted Node runtime PID, backgrounds the app, and verifies `SessionService` runs with `isForeground=true` and no visible notification record before restoring the original permission state and returning to chat.
- **Proof.** Require exit zero, the command journal, saved `*-services.txt` (`isForeground=false` while visible, `isForeground=true` when backgrounded), `*-notifications.txt` with the active app notification when allowed and absent when revoked, and screenshots. Settings and permissions are restored by the harness even on failure.

## Gotchas

- `POST_NOTIFICATIONS` is a required app permission; the app does not auto-prompt on launch and only requests it when tapping `Grant` on `Grant Permissions`.
- Permission revocation can restart Android's app process; continuity is asserted within the allowed and revoked phases separately.
- Idle background notifications automatically hide after 5 minutes (`SessionNotificationTracker`); the 15-second background check runs inside that window.
- This runs on a shared device. Avoid concurrent user interaction while the harness changes rotation or opens notifications.
