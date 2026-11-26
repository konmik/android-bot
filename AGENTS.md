# Repository Guidelines

## Project Overview

The app is an Android automation bot built with Kotlin Multiplatform and Compose. Its chat UI connects to a Pi coding agent running through Node.js in a bundled Linux environment under PRoot.

The agent calls remote AI models, works with local project files and shell tools, and can control the phone through an Android accessibility service. A foreground service keeps project chat sessions running when the UI is closed.

The Android rewrite lives in `:rewrite`, a Compose app that builds and installs independently.

`agent/.agents/skills/` contains the skills and their supporting scripts supplied to Pi. Skill paths are relative to `agent/`. Edit these files there; the runtime build packages them into the bundled Linux environment.

## Build and Tests

Run from the repository root:

- `.\gradlew.bat :androidApp:assembleDebug` builds the APK and prepares runtime assets; preparation requires Python and Node.js.
- `.\gradlew.bat :rewrite:assembleDebug` builds the rewrite APK.
- `.\gradlew.bat gateway:checkAll` runs source checks, `checkInspections`, lint, and tests for the rewrite only.
- `.\gradlew.bat :shared:connectedAndroidDeviceTest` tests shared Android code.
- `.\gradlew.bat :androidApp:connectedDebugAndroidTest` tests the app UI.
- `node --test "tests/runtime/*.test.mjs"` tests runtime scripts.

Run `.\gradlew.bat verify` before merging changes. Fix any failures before merging.

VERIFY IS NOT A TEST DO NOT RUN IT WHEN ALL TESTS ARE REQUIRED TO RUN

Run `checkSlow` only when the user explicitly requests it.

When starting the Android emulator is necessary, use `Start-Process -WindowStyle Hidden`.

Pass `-allow-host-audio` when starting the emulator to enable microphone input.

## Editing Constraints

- Mutable state in static context is forbidden.
- Keep properties free of IO and heavy computations. Use explicit functions for that work.
- Register every rewrite timeout in `constants.gradle`.
- Never edit instructions unless the user explicitly asks you to.
- Run formatters and add comments only when explicitly requested.
- Never control UI visibility from non-Compose functions.
- Push only when explicitly requested.
- Use Pi's public APIs. Do not access its databases, private storage layout, or internal source modules directly, patch its source, or copy private implementation logic. If a required API is missing, identify the missing API before implementing the integration.

## Android Quality Rules

Follow [android-app-strategy/rules.md](android-app-strategy/rules.md).

A stateful component has a defined lifecycle and owns state, provides access to state, or performs IO. Examples include ViewModels, repositories, and services. Each stateful component must expose its state through a single read-only StateFlow. The state must be an immutable class or a sealed class representing different immutable states in the component's lifecycle.

| Rule | Enforcement |
| --- | --- |
| Inject owning components directly; read their state inside the consumer. | `checkKoinRegistrations` rejects state flow constructor dependencies. |
| Register dependency classes with `viewModelOf(::Type)` or `singleOf(::Type)`. | `checkKoinRegistrations` rejects construction helpers and other registration forms. |
| Koin dependency constructors, including alternate constructors, accept owning classes. Pass request data and callbacks to operation methods. | `checkKoinRegistrations` follows the dependency graph and rejects callback and value constructor inputs, including aliases and wrappers. |

## Tests

- Use MockK mocks instead of handwritten test doubles.
- Rules about mocks apply equally to fakes, stubs, spies, and other test doubles. Replacing a mock with another test double does not bypass those rules.
- Keep real test data, state flows, and synchronization signals separate from mocked dependencies.

## Other

- `spec/` is a worktree of this repository on the orphan branch `spec`.
