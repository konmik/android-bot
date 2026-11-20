# Task name
Lint state data classes for immutable properties

## Task description
Write a lint check that requires every property in a state data class to hold immutable data.

## Details
Use the existing state-flow check to find published state types, including nested data classes and sealed variants. Inspect properties declared in both constructors and class bodies. Flag mutable properties and types, custom getters, delegates, callbacks, and runtime handles. Report the offending property and the reason.
