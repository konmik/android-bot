# Task name
Add analytics for scheduled tasks, successful setups, and created bots

## Task description
Add analytics tracking for scheduled tasks, successful setups, created bots, and other key product events.

## Details
- Builds on Firebase Analytics setup from `configure-firebase-and-add-metrics-and-crashlytics` via an injected analytics abstraction in `:androidApp` following Android architecture rules.
- Track scheduled task lifecycle and execution events in `ScheduleTasks`, `ScheduleService`, and `ProjectSessionScheduledTurn` (created, edited, deleted, triggered, succeeded, failed).
- Track successful setup completions across `Readiness`, provider/model authentication (`ProviderAuthentication`, `ProviderSessionCoordinator`), ADB/device control setup (`AdbSetup`, `AdbPairing`), web search configuration (`SearchConfiguration`), and backup configuration (`BackupSettings`).
- Track bot (project) creation and lifecycle events in `Project`, `ProjectStore`, and `NewProjectViewModel` (bot created, deleted, chat created).
- Track additional core product usage events (such as chat prompt sent, dictation used, backup/restore completed, and device control used) without logging PII, prompt text, credentials, bot names, or other sensitive user data.
