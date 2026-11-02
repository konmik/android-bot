# Task name

Rewrite the entire app to the component graph architecture

## Task description

Rewrite the entire app to the architecture described in the attached documents. Add this architecture information to android-app-strategy and remove all rules in android-app-strategy that contradict the new rules.

## Details

Apply the architecture throughout the Android application's Kotlin codebase, including screens, ViewModels, background services, incoming API handlers, shared components, and external IO integrations. Preserve existing application behavior while reorganizing responsibilities, dependencies, and state composition.

ViewModels and services are roots of the component graph. External gateways encapsulate IO and external APIs with private implementation state. Stateful components publish immutable application state through one read-only StateFlow. Dependency state composition uses combine and a pure function, with the published output excluded from its own inputs.

Registries supply shared component instances by context. Koin scopes can provide this behavior. Consumers for the same context receive the same instances; different contexts receive separate instances.

### Architecture documents

The task includes all five documents:

- [Component graph architecture](component-graph.md)
- [Stateful component rules](stateful-components.md)
- [External gateway rules and candidates](external-gateways.md)
- [Service rules](services.md)
- [Chat and search component graph example](component-graph-example.md)

### Android app strategy

- Incorporate the attached architecture rules and example into android-app-strategy.
- Remove or replace contradictory architecture rules, including the old IO-based definition of stateful components, prescribed repository/service ownership of shared state, and lifecycle requirements for all components.
- Align the associated architecture checks with the revised rules.
