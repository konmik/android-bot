# Stateful component rules

Use a consistent state contract and dependency composition approach throughout the Kotlin app.

## Stateful components

- A stateful component is a kind of gateway that exposes immutable application state through one read-only `StateFlow`.
- Each component has one responsibility.
- Each piece of state has one authoritative owner. Other components observe or derive from that state.
- Published state is an immutable data class or a sealed hierarchy of immutable states.
- Keep mutable implementation state and runtime resources private. Published state contains data.
- Expose actions and command results through methods.
- Share components when ViewModels or services need the same state or behavior.

## State updates and dependency composition

- Update the component's own state from operation results and external events.
- When deriving state from dependency states, use `combine` and one pure function.
- For dependency-derived state, use the same function for the initial state and subsequent dependency updates.
- The component's published state is the destination. Never feed it back into its own `combine`.
- Keep dependencies flowing in one direction, without cycles.
- Keep IO and commands outside the composition function. Dependency observation, state calculation, and actions have distinct roles.
- Calculate ongoing dependency state from observed emissions. Reading current values for initialization or command decisions does not replace observation.

## ViewModels and Compose

- Lifecycle rules apply to ViewModels through existing Android lifecycle owners and coroutine scopes.
- Screens receive application state through their owning ViewModel and send actions through its methods.
- Compose owns layout, scrolling, focus, animations, and short lived presentation state.
