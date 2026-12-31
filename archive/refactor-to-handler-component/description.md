# Task name
Refactor to handler component

## Task description
Explicitly refactor to the handler component according to the android-architecture skill.

## Details
Per the android-architecture component graph specification, a handler is a root of the component graph that distributes events to other components when an event does not come from UI or services or cannot be encapsulated into a single stateful component. A handler selects and coordinates its dependencies, calls other components directly or exposes an event channel for other components to collect, avoids callbacks, and publishes no state.
