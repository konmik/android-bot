# Component graph architecture

The app is built from components that depend on each other. These dependencies form a graph with no cycles.

The UI and services are the roots of the graph. All work starts in a root. The UI shows screens and handles user actions. A service handles external events.

Below the roots are two kinds of components:

- A stateful component holds application state and publishes it. A ViewModel is a stateful component that serves one screen.
- An external gateway talks to a system outside the app. It publishes no state.

Screen data, user actions, and external events determine which components are needed and how they connect.

## Fundamental rules

These rules apply throughout the codebase. Functions perform actions. Data represents action results or models state. Keep actions and data separate. Never represent actions as data, including Redux-style action objects. Never embed functions, callbacks, handles, or promised actions in data.

## Calls down and state up

![Calls down and state up](calls-down-state-up.png)

Calls flow down from consumers to their dependencies through methods. State flows up from dependencies to their consumers through state collection. Dependencies remain one-way and acyclic.

Calls are simple function calls that accept arguments and return result data. Functions do not return `Deferred`, state, flows, or other non-data objects. Functions do not install callbacks.

When an action is asynchronous and the caller needs its result, use a suspend function. The caller waits for the function to complete and receives the result data when it's ready.

## Gateway

Gateways encapsulate IO operations and requests to external APIs or other entities that are external to the component graph.

Each gateway defines its own operation contracts. Operations use coroutines and return `Result` when failures are expected.

## Stateful component

A stateful component encapsulates a state and methods that affect the state.

In the grand scheme of things, methods of a stateful component are the cause, state is a relay point, and subscribers to the state are the effect.

On Android state is exposed by creating a public property with immutable state through one read-only `StateFlow`. Mutable implementation details remain private.

## Registries

A component registry keeps a private collection of component instances indexed by context, such as a conversation ID, tab ID, etc.

See [component registries](component-registry.md).

## Designing the graph

- Components, including external gateways, stateful components, ViewModels, and services, must not accept, store, expose, register, or invoke callbacks. Collecting state is the only exception, and it is done using collect methods.
- Start with the data and user actions required by UI or services.
- Let each ViewModel or service select the external gateways and stateful components needed for its purpose.
- Define component boundaries from those requirements.
- Reuse component types across roots. Use a shared registry to share component instances for the same context.

The ViewModel is the final decision maker for its screen's dependencies, orchestration, and published state. A service selects and coordinates dependencies for externally triggered work. Each root can use external gateways directly or through stateful components, according to its requirements.

## State composition

State types contain only plain immutable data and must not declare functions, custom getters, or overrides. Model state using data classes and sealed interfaces to represent its different stages. State never contains references to non-data objects, including `Deferred`, resource handles, or native objects. State can contain system objects only if they are immutable and properly implement equals contract by value. 

State must be modeled by data required by the view, hierarchy of data must reflect the view hierarchy.

## ViewModels and Compose

Compose receives the component data it needs through the ViewModel's screen state. It renders that state and forwards application actions to the ViewModel.

Compose owns layout, scrolling, focus, animations, short-lived presentation state, and input state such as text boxes.
