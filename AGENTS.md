# Repository Guidelines

## Project Overview

The app is an Android automation bot built with Kotlin Multiplatform and Compose. Its chat UI connects to a Pi coding agent running through Node.js in a bundled Linux environment under PRoot.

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

## MVVM Architecture

- Do not join together classes with different purposes or different lifecycles.
- Compose functions must never perform IO directly, only via ViewModel state.
- A screen must receive its state only through its ViewModel, never through screen parameters.
- A small piece of state, such as an ID, can be passed to a screen through SavedState in its ViewModel or through a serialized Destination data class.
- Every screen must have a serializable Destination data class and must be navigated to using the navigation library.
- Use standard navigation methods unless there is a requirement to override them.
- Koin dependencies used in Compose components must be passed as default function parameters. Never inject them or call get inside the function body.
- Store data shared by screens in immutable AppState, owned by AppStateService. Inject the service and collect its StateFlow where needed.
- State in a ViewModel must be represented with an immutable data class and exposed via StateFlow.
- Only data goes into StateFlow. Other values, such as job references, are not UI state and belong in normal fields inside the ViewModel.
- Keep state shared between screens in a service or repository. ViewModels subscribe to that state and expose it to Compose UI components, which subscribe through the ViewModel.
- A ViewModel is not a place to save all UI state. It is a place that survives restart and must maintain connections between components across Android lifecycles.

| Rule | Enforcement |
| --- | --- |
| Screens are independent. Pass only launch arguments through navigation. Keep screen state and work in the owning ViewModel. | `checkScreenBoundaries` and `AppStateBoundaryTest` reject shared screen state and dependencies between screen ViewModels. |

## Other

- Put each screen in its own folder under `ui/`.
- `spec/` is a worktree of this repository on the orphan branch `spec`.
