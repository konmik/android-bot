## ADB pairing

### Disable authorization timeout

- Pairing includes a step to turn on Disable adb authorization timeout in Developer options.
- The app verifies whether Android's ADB authorization timeout is disabled.
- Pairing finishes only after ADB is connected and authorization timeout is disabled.
- When ADB is connected and authorization timeout is still enabled, pairing guides the user to Developer options and completes automatically once timeout is disabled.

*Spec*

- Read `adb_allowed_connection_time` from `Settings.Global`, where `0` means the authorization timeout is disabled, and observe changes with a `ContentObserver`.
- Open Developer options using `Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS` with `FLAG_ACTIVITY_NEW_TASK` and `FLAG_ACTIVITY_CLEAR_TOP`.
