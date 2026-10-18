# Repository Guidelines

## Build and Tests

Run from the repository root:

- `.\gradlew.bat :androidApp:assembleDebug` builds the APK and prepares runtime assets; preparation requires Python and Node.js.
- `.\gradlew.bat :shared:connectedAndroidDeviceTest` tests shared Android code.
- `.\gradlew.bat :androidApp:connectedDebugAndroidTest` tests the app UI.
- `node --test "tests/runtime/*.test.mjs"` tests runtime scripts.

Do not test build scripts.

Run Android device commands and tests only on the device that contains "personal" in its name.

## Editing Constraints

- Run formatters and add comments only when explicitly requested.
- Push only when explicitly requested.

## Other

- Put each screen in its own folder under `ui/`.
- `spec/` is a worktree of this repository on the orphan branch `spec`.
