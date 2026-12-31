# Repository Guidelines

## Project Overview

The app is an Android automation bot built with Kotlin and Compose. Its chat UI connects to a Pi coding agent running through Node.js in a bundled Linux environment under PRoot.

The agent calls remote AI models, works with local project files and shell tools, and can control the phone through local Android debugging and a privileged helper process. A foreground service keeps project chat sessions running when the UI is closed.

`agent/.agents/skills/` contains the skills and their supporting scripts supplied to Pi. Skill paths are relative to `agent/`. Edit these files there; the runtime build packages them into the bundled Linux environment.

## Build and Tests

Run from the repository root:

- `.\gradlew.bat :androidApp:assembleDebug` builds the development APK and prepares runtime assets; preparation requires Python and Node.js.
- `python scripts/release/prepare_github_release.py` builds and verifies the two split signed APKs (`arm64-v8a` and `x86_64`) for GitHub Releases.
- `.\gradlew.bat check` runs source checks, strategy/CRAP/runtime tests, debug lint, debug unit tests, and debug Android tests.
- `.\gradlew.bat checkAll` builds debug and release APKs and runs every source check, inspection, lint, unit test, Android test, slow test, coverage verification, and CRAP check.
- `.\gradlew.bat :androidApp:connectedDebugAndroidTest` tests the app UI.
- `node --test "tests/runtime/*.test.mjs"` tests runtime scripts.

The app is distributed only through GitHub Releases, not Google Play. Only build the debug APK for development and the two split signed APKs for GitHub Releases; do not add AAB, Play Asset Delivery, or other Google Play packaging.

Run `.\gradlew.bat checkAll` before merging changes or when all checks, tests, coverage verification, and CRAP checks are required. Fix any failures before merging.

Run `.\gradlew.bat verify` for fast source checks only.

VERIFY IS NOT A TEST DO NOT RUN IT WHEN ALL TESTS ARE REQUIRED TO RUN

Run `checkSlow` on its own only when the user explicitly requests it, or as part of `checkAll` before merging.

When starting the Android emulator is necessary, use `Start-Process -WindowStyle Hidden`.

Pass `-allow-host-audio` when starting the emulator to enable microphone input.

Release signing keys are stored in `C:/g/_p/MyPrivateBot/`.

## Editing Constraints

- Mutable state in static context is forbidden.
- Dependencies declared in Koin must only be instantiated through Koin and never instantiated in place.
- Side effects in `update` lambdas are strictly forbidden.
- Never represent the absence of data with empty data. Use `null` instead.
- Keep properties free of IO and heavy computations. Use explicit functions for that work.
- Never edit instructions unless the user explicitly asks you to.
- Run formatters and add comments only when explicitly requested.
- Never control UI visibility from non-Compose functions.
- Never keep or add production features solely to satisfy tests; update or remove obsolete tests when a requirement is not needed.
- Push only when explicitly requested.
- Use Pi's public APIs. Do not access its databases, private storage layout, or internal source modules directly, patch its source, or copy private implementation logic. If a required API is missing, identify the missing API before implementing the integration.

## Android Code Quality Rules

Follow `${env:SHARED_SKILLS}/android-architecture/spec`.

## Spec

- `spec` - folder containing feature requirements and spec, check if when refactoring to not delete necessary code by mistake

## Tests

- Use MockK mocks instead of handwritten test doubles.
- Rules about mocks apply equally to fakes, stubs, spies, and other test doubles. Replacing a mock with another test double does not bypass those rules.
