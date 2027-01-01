# Settings and telemetry

Settings organizes connections, automation, backup, and system controls from Main -> Settings.

## Sub-features

- Under Connections, show `Providers and models` (opening providers before `Default model`), `Device control`, `Web search`, and `Screen unlock`.
- Under Automation, show `Schedule` with active scheduled task count and history.
- Under Backup, show `Connection` and `Back up now`.
- Under System, show `App information` (version, RAM, disk usage), `Analytics and crash reports` switch (enables or disables Firebase Analytics and Crashlytics collection, persisted across restarts), `Data policy`, and `Open-source licenses`.

## How to get to it (user POV)

From Chat, tap `Back` to return to Main, then tap the top-bar `Settings` icon. Inspect `Providers and models` and scroll to `System` to toggle `Analytics and crash reports` or open `App information`, `Data policy`, and `Open-source licenses`.

## Driving it with ADB

Preconditions: launch and doctor pass, idle chat, and no concurrent driver.

Run `python $verify drive --run $run --feature settings`. It navigates Chat `Back` -> Main `Settings`, verifies `Providers and models` and `Device control`, scrolls to `System` (`App information`, `Analytics and crash reports`, `Data policy`, `Open-source licenses`), toggles `Analytics and crash reports`, leaves and reopens `Settings` to confirm persistence, restores the original switch state (even on failure), opens `App information` to confirm `Version`, and returns to chat.

Retain `settings-<id>/actions.jsonl`, `result.txt`, `process-proof.json`, and Settings/System/App information XML and PNGs.

## Gotchas

- `Analytics and crash reports` is enabled by default in release builds and disabled until Firebase is configured in debug builds, while the persisted switch state updates immediately in both build types.
- Always restore the original switch state so verification leaves user telemetry preferences unchanged.
