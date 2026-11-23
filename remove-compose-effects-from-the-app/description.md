# Task name
Remove Compose effects from the app

## Task description
Remove all Compose effects wherever possible. Move application logic into the owning ViewModel and clean up the affected code. Review and simplify the data and action flow using the architecture docs and examples. Add a lint check against `SideEffect` and other Compose effect APIs.

## Details

- Review every production Compose effect and its surrounding state and action flow. Apply the component graph, state ownership, and concurrency rules in `android-app-strategy/` and use the architecture examples. Have Compose render immutable screen state from one read-only `StateFlow` and forward application actions through ViewModel methods. Remove redundant state, relays, and callbacks made obsolete by the changes.
- Keep scrolling, focus, layout, and other presentation work in Compose. Use declarative APIs, direct event handlers, or lifecycle APIs that match the owner. Preserve existing behavior, including chat scroll position, permission and activity results, sign-in, and resource cleanup. Keep an effect only when the required behavior cannot be preserved without it, and record the reason at that specific use in the lint check.
- Add the rule to the existing Gradle source checks. Cover `SideEffect`, `LaunchedEffect`, `DisposableEffect`, `produceState`, lifecycle effect APIs, and helpers that recreate the same effect pattern. Catch aliased imports and qualified calls. Review test usages and keep any required test fixture exemptions narrowly scoped. Verify rejection of forbidden calls and acceptance of scoped exemptions and ordinary state reads.
