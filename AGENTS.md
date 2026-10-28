# Repository Guidelines

## Project Overview

MyBot is an Android AI assistant built with Kotlin Multiplatform and Compose. Its chat UI connects to a Pi coding agent running through Node.js in a bundled Linux environment under PRoot.

The agent calls remote AI models, works with local project files and shell tools, and can control the phone through an Android accessibility service. A foreground service keeps project chat sessions running when the UI is closed.

`agent/.agents/skills/` contains the skills and their supporting scripts supplied to Pi. Skill paths are relative to `agent/`. Edit these files there; the runtime build packages them into the bundled Linux environment.

## Build and Tests

Run from the repository root:

- `.\gradlew.bat :androidApp:assembleDebug` builds the APK and prepares runtime assets; preparation requires Python and Node.js.
- `.\gradlew.bat :shared:connectedAndroidDeviceTest` tests shared Android code.
- `.\gradlew.bat :androidApp:connectedDebugAndroidTest` tests the app UI.
- `node --test "tests/runtime/*.test.mjs"` tests runtime scripts.

Run `.\gradlew.bat verify` before merging changes. Fix any failures before merging.

VERIFY IS NOT A TEST DO NOT RUN IT WHEN ALL TESTS ARE REQUIRED TO RUN

Never add tests that deliberately wait for real time to pass or for a deferred system event to the normal test suite. Use fake time or deterministic signals. Keep tests that require real delays or deferred system events under `.\gradlew.bat verifySlow`. Run `verifySlow` only when the user explicitly asks for it.

Prefer Kotlin-only local tests, then Robolectric, then on-device tests. All off-device tests must use mock time instead of real delays.

Do not test build scripts.

Tests must never require third-party dependencies beyond the standard test frameworks. Use local fixtures or test doubles. Do not require external source checkouts, runtime package imports, live services, or credentials.

Run Android device commands and tests only on the device that contains "personal" in its name.

When starting the Android emulator is necessary, use `Start-Process -WindowStyle Hidden`.

Pass `-allow-host-audio` when starting the emulator to enable microphone input.

## Editing Constraints

- Never edit instructions unless the user explicitly asks you to.
- Run formatters and add comments only when explicitly requested.
- Push only when explicitly requested.
- Use Pi's public APIs. Do not access its databases, private storage layout, or internal source modules directly, patch its source, or copy private implementation logic. If a required API is missing, identify the missing API before implementing the integration.

## Other

- Put each screen in its own folder under `ui/`.
- Store data shared by screens in immutable AppState, owned by AppStateService. Inject the service and collect its StateFlow where needed.
- `spec/` is a worktree of this repository on the orphan branch `spec`.
