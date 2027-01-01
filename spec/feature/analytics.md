## Analytics

### Tracked events

- `setup_completed` - all setup requirements become ready after startup, logged once per install.
- `setup_step_completed` - a setup step becomes ready with `step=model`, `step=device_control`, `step=screen_credential` (`detail=pin|password|none`), or `step=web_search` (`detail=<engine_id>`).
- `model_selected` - a user selects a default model with `provider=<provider_id>` and `model_id=<model_id>`.
- `backup_finished` - a running backup finishes with `succeeded=true|false`.
- `bot_created` - a new bot is added from the UI or agent tools.
- `bot_deleted` - an existing bot is removed from the UI or agent tools.
- `chat_message_sent` - a user submits a chat message with `origin=open_chat|bot` and `has_attachments=true|false`, excluding scheduled turns.
- `voice_dictation_completed` - voice dictation produces a non-blank transcript.
- `scheduled_task_created` - a new scheduled task is added with `schedule_kind=once|cron` and `action_kind=pi|shell|intent`.
- `scheduled_task_cancelled` - an existing scheduled task is cancelled.
- `scheduled_task_deleted` - an existing scheduled task is removed.
- `scheduled_task_finished` - a scheduled task run finishes with `action_kind=pi|shell|intent` and `status=completed|dispatched|failed|interrupted`.

### Crash reporting

- Unhandled crashes are collected automatically by Firebase Crashlytics.
- Non-fatal exceptions are reported for:
  - `session_foreground_start` - foreground notification start fails in the session service.
  - `schedule_service_start` - starting the schedule service fails on a scheduled alarm broadcast.
  - `session_service_start` - starting the session service fails during boot or package-replace recovery.
  - `scheduled_task_execution` - an unexpected exception escapes scheduled task execution.
  - `chat_open` - an unexpected exception escapes opening a chat or bot.
  - `project_backup` - an unexpected exception escapes a backup run.

### Privacy and collection rules

- Analytics events never include user prompts, transcripts, bot names, folder paths, commands, credentials, or server hosts.
- Non-fatal exception reports strip raw exception and cause messages while preserving exception class names, stack traces, and a closed source label so user prompts, paths, commands, credentials, and server hosts are never sent.
- `CancellationException` is never recorded as a non-fatal exception.
- Advertising ID collection, ad personalization signals, and ad user data are disabled.
- Analytics and Crashlytics collection are disabled on debug and slow builds by default and enabled on release builds when Firebase configuration is present.
- A Settings toggle lets the user disable Firebase Analytics and Crashlytics collection. It is enabled by default, persisted across restarts, and stops further analytics events and crash reports when turned off.
- Crashlytics mapping file upload is enabled on release builds only when Firebase configuration is present.

*Spec*

- External analytics and crash reporting live in separate packages outside main app logic.
- A pure function transforms typed app event data into Firebase event names and parameters.
- `AppAnalytics` runs the pure transform and dispatches events to Firebase Analytics on an IO dispatcher, persisting once-only events synchronously in preferences, checking the persisted collection preference, returning `Result<Unit, String>`, and updating Firebase Analytics collection state when toggled.
- `CrashReporter` encapsulates throwable sanitization and source label mapping on an IO dispatcher, checks the persisted collection preference, returns `Result<Unit, String>`, updates Firebase Crashlytics collection state when toggled, and skips dispatch when disabled or when Firebase is not initialized.
- `TelemetrySettingsStore` persists the collection toggle in private preferences and `TelemetrySettings` owns the loaded, saving, and failure state while serializing store persistence and Firebase SDK synchronization.
- Firebase configuration is read directly from an external `google-services.json` path without copying or committing the file to the repository.
