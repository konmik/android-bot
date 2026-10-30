# Android Quality Rules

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
- A stateful component has a defined lifecycle and owns state, provides access to state, or performs IO. ViewModels, repositories, and services are examples.
- Each stateful component must expose its state through a single read-only StateFlow. Its state must be an immutable class or a sealed hierarchy of immutable lifecycle states.
- Keep mutable runtime resources private. Command results and resource operations remain methods. Components without published state do not need an empty StateFlow.
- Only data goes into StateFlow. Other values, such as job references, are not UI state and belong in normal fields inside the ViewModel.
- Keep state shared between screens in a service or repository. ViewModels subscribe to that state and expose it to Compose UI components, which subscribe through the ViewModel.
- A ViewModel is not a place to save all UI state. It is a place that survives restart and must maintain connections between components across Android lifecycles.

| Rule | Enforcement |
| --- | --- |
| Screens are independent. Pass only launch arguments through navigation. Keep screen state and work in the owning ViewModel. | `checkScreenBoundaries` rejects shared screen state and dependencies between screen ViewModels. |
| Keep classes final or sealed and compose behavior. | `checkComposition` |
| Supply dependencies through constructors and Compose defaults. | `checkDependencyInjection` |
| Register and obtain ViewModels through Koin. | `checkViewModels` |
| Expose component state through one StateFlow of immutable state. | `checkStateFlows` |
| Keep mutable state out of static contexts. | `checkStaticState` |
| Use named construction references for Koin singletons. | `checkKoinRegistrations` |
| Avoid internal visibility in a single-module app. | `checkVisibility` |
| Use imports instead of fully qualified references. | `checkFullyQualifiedNames` |
| Return and handle Result for application failures. | `checkFailureResults` and Kotlin return-value compiler checks |
| Give atomic file transactions one owner. | `checkFailureResults` |

- Put each screen in its own folder under `ui/`.

## Kotlin and Dependencies

- Keep project classes final or sealed. Use composition and interfaces for behavior. Sealed classes represent closed groups of alternatives.
- Supply dependencies through constructor parameters. Android component factories and named Koin bindings own graph construction.
- Register ViewModels with Koin and resolve them through Koin lifecycle APIs.
- Use `singleOf(::Type)` or a named construction function for Koin singletons.
- Do not use `internal` visibility in a single-module app.
- Import types and functions instead of using fully qualified names in code.
- Return `Result.Success` or `Result.Failure` for application failures. Handle every result. Preserve coroutine cancellation and native API exception contracts.
- Give atomic file writes one transaction owner that commits or rolls back every attempt.

## Tests

Never add tests that deliberately wait for real time to pass or for a deferred system event to the normal test suite. Use fake time or deterministic signals. Keep tests that require real delays or deferred system events under `.\gradlew.bat verifySlow`. Run `verifySlow` only when the user explicitly asks for it.

Prefer Kotlin-only local tests, then Robolectric, then on-device tests. All off-device tests must use mock time instead of real delays.

Do not test build scripts.

Tests must never require third-party dependencies beyond the standard test frameworks. Use local fixtures or test doubles. Do not require external source checkouts, runtime package imports, live services, or credentials.
