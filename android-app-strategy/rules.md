# Android Quality Rules

## Component Graph Architecture

Follow the [component graph architecture](architecture/component-graph.md), [stateful component rules](architecture/stateful-components.md), [external gateway rules](architecture/external-gateways.md), [component registries](architecture/component-registries.md), [service rules](architecture/services.md), and [chat and search example](architecture/component-graph-example.md).

- ViewModels and services are roots. Each selects the components and external gateways needed for its screen, event, or request.
- External gateways encapsulate cohesive IO capabilities. Keep connections, session IDs, buffers, caches, and request tracking private. Expose operations, results, and streams of external events.
- Stateful components are gateways that also publish immutable application state through one read-only StateFlow. Published state is a data class or a sealed hierarchy and contains data only.
- Give each piece of application state one authoritative owner. Share component instances through a registry indexed by context. The same context resolves the same instance; different contexts resolve separate instances.
- End component registry class names with `Registry`.
- Keep dependencies acyclic. Components and gateways are independent of the ViewModel or service using them.
- Derive dependency state with combine and one pure function. Use that function for initial values and subsequent emissions. Never feed the published output back into its own combine.
- Update local state from operation results and external events. Keep IO, commands, and side effects outside pure state composition.
- Lifecycle rules apply to ViewModels through Android lifecycle owners and coroutine scopes. Other components and gateways have no mandatory cleanup lifecycle. Keep required resource coordination private.
- Compose renders application state from its owning ViewModel and forwards actions to that ViewModel. Compose owns layout, scrolling, focus, animations, and short lived presentation state.
- Pass launch arguments through SavedState or serializable Destination data classes. Each screen has its own Destination and uses the navigation library.
- Use standard navigation methods unless a requirement calls for overriding them.
- Resolve Compose ViewModels through default function parameters. Select components and external gateways in the ViewModel's dependency graph.

| Rule | Enforcement |
| --- | --- |
| Screens are independent. Pass only launch arguments through navigation. Keep screen state and work in the owning ViewModel. | `checkScreenBoundaries` rejects shared screen state and dependencies between screen ViewModels. |
| Keep classes final or sealed and compose behavior. | `checkComposition` |
| Supply dependencies through constructors; Compose resolves only ViewModels through defaults. | `checkDependencyInjection` |
| Register and obtain ViewModels through Koin. | `checkViewModels` |
| Publish application state through one read-only StateFlow; expose gateway events as Flow and keep implementation state private. | `checkStateFlows` |
| Keep mutable state out of static contexts. | `checkStaticState` |
| Register dependencies with `viewModelOf(::Type)` or `singleOf(::Type)`; inject owning components directly. | `checkKoinRegistrations` |
| Avoid internal visibility in a single-module app. | `checkVisibility` |
| Use imports instead of fully qualified references. | `checkFullyQualifiedNames` |
| Return and handle Result for application failures. | `checkFailureResults` and Kotlin return-value compiler checks |
| Give atomic file transactions one owner. | `checkFailureResults` |

- Put each screen in its own folder under `ui/`.

## Kotlin and Dependencies

- Keep project classes final or sealed. Use composition and interfaces for behavior. Sealed classes represent closed groups of alternatives.
- Supply dependencies through constructor parameters. Android component factories and named Koin bindings own graph construction.
- Register ViewModels with Koin and resolve them through Koin lifecycle APIs.
- Register dependencies with `viewModelOf(::Type)` or `singleOf(::Type)`. Use named construction functions for platform setup. Inject components directly and read their state inside the consumer.
- Do not use `internal` visibility in a single-module app.
- Import types and functions instead of using fully qualified names in code.
- Return `Result.Success` or `Result.Failure` for application failures. Handle every result. Preserve coroutine cancellation and native API exception contracts.
- Give atomic file writes one transaction owner that commits or rolls back every attempt.

## Tests

Never add tests that deliberately wait for real time to pass or for a deferred system event to the normal test suite. Use fake time or deterministic signals. Keep tests that require real delays or deferred system events under `.\gradlew.bat verifySlow`. Run `verifySlow` only when the user explicitly asks for it.

Prefer Kotlin-only local tests, then Robolectric, then on-device tests. All off-device tests must use mock time instead of real delays.

Do not test build scripts.

Tests must never require third-party dependencies beyond the standard test frameworks. Use local fixtures or test doubles. Do not require external source checkouts, runtime package imports, live services, or credentials.
