# External gateway rules

An external gateway encapsulates IO operations and requests to external APIs, including APIs that run locally. It can own private implementation state. Stateful components publish immutable application state.

## Rules

- Encapsulate one cohesive external capability.
- Keep session IDs, connections, request tracking, buffers, and caches private.
- Expose operations that return results or streams of external events.
- Keep implementation state out of the public API, including `StateFlow` and state getters.
- Translate external protocols and failures into values callers can use.
- Let the consuming ViewModel, service, or stateful component decide how results and events affect application state.
- ViewModels, services, and stateful components can call external gateways directly.
- Receive context through construction or method arguments. Consumers depend on external gateways.
