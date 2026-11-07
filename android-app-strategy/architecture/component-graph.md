# Component graph architecture

The application is a graph of external gateways and stateful components. ViewModels and services are roots of that graph. A ViewModel serves a screen; a service serves external events or requests.

Screen data, user actions, and external events or requests determine which components are needed and how they connect.

## Fundamental rules

These rules apply throughout the codebase. Functions perform actions. Data represents action results or models state. Keep actions and data separate. Never represent actions as data, including Redux-style action objects. Never embed functions, callbacks, or promised actions in data.

## Calls down and state up

```mermaid
flowchart TB
    subgraph Top[" "]
        UI["Compose"]
        S["Service"]
    end

    VM["ViewModel"]
    C1["Stateful component 1"]
    C2["Stateful component 2"]
    G["Gateways"]

    UI <--> VM
    VM <--> C1
    S <--> C2
    C1 <--> C2
    C2 --> G

    style Top fill:transparent,stroke:transparent
```

Calls flow down from consumers to their dependencies through methods. State flows up from dependencies to their consumers through state collection. Dependencies remain one-way and acyclic.

Calls are simple function calls that accept arguments and return result data. Functions do not return `Deferred`, state, flows, or other non-data objects. Functions do not install callbacks.

When an action is asynchronous and the caller needs its result, use a suspend function. The caller waits for the function to complete and receives the result data when it's ready.

## Gateways and stateful components

External gateways encapsulate IO operations and requests to external APIs. An API can run locally, as Pi and search do, and still be external to the application's component model.

An external gateway can keep private implementation state, such as a session ID, connection, or pending requests. Its public API exposes operations, results, and external events. It does not publish its internal state.

A stateful component is a kind of gateway that additionally exposes immutable application state through one read-only `StateFlow`. Mutable implementation details remain private.

Each gateway defines its own operation contracts. Operations use coroutines and return `Result` when failures are expected. Operation results contain only data.

## Registries

A component registry keeps a private collection of component or gateway instances indexed by context, such as a conversation ID. It supplies the instance required by a ViewModel or service.

Roots using the same registry and context receive the same registered instance. Different contexts receive separate instances of the same component type.

For example, a chat screen's ViewModel and a scheduled prompt service use the same chat registry to obtain the component for the same conversation.

End component registry class names with `Registry`. See [component registries](component-registries.md).

## Designing the graph

- Components, including external gateways, stateful components, ViewModels, and services, must not accept, store, expose, register, or invoke callbacks. Collecting state is the only exception.
- Start with the data and user actions required by Compose and the external events or requests handled by services.
- Let each ViewModel or service select the external gateways and stateful components needed for its purpose.
- Define component boundaries from those requirements.
- Reuse component types across roots. Use a shared registry to share component instances for the same context.
- Keep dependencies flowing in one direction, without cycles.

The ViewModel is the final decision maker for its screen's dependencies, orchestration, and published state. A service selects and coordinates dependencies for externally triggered work. Each root can use external gateways directly or through stateful components, according to its requirements.

## State composition

State contains only immutable data. Model state using data classes and sealed interfaces to represent its different stages. State never contains references to non-data objects, including `Deferred`, resource handles, or native objects.

Data classes must not contain methods. Keep behavior separate from data.

- Stateful components publish immutable state that their consumers need.
- Components can update their own state from operation results and external events.
- The ViewModel combines the required dependency states into one immutable screen state.
- When deriving state from dependency states, use `combine` and a pure function.
- For dependency-derived state, use the same function for the initial state and subsequent dependency updates.
- The published state is the destination. Never feed a component's own published state back into its `combine`.
- Apply the same composition rules when a stateful component depends on other component states.
- Process gateway results and external events through operations that update the relevant application state. Keep IO and commands outside pure composition functions.

## ViewModels and Compose

Compose receives the component data it needs through the ViewModel's screen state. It renders that state and forwards application actions to the ViewModel.

Compose owns layout, scrolling, focus, animations, and short lived presentation state.

Lifecycle rules apply to ViewModels through existing Android lifecycle owners and coroutine scopes. Other components and gateways have no required cleanup lifecycle.
