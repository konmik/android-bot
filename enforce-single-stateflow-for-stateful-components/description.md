# Task name
Enforce a single StateFlow for stateful components

## Task description
Add the following definition and rule to AGENTS.md, then enforce the rule:

A stateful component has a defined lifecycle and owns state, provides access to state, or IO. Examples are: ViewModel, Repository, Service. Each stateful component must only expose a single StateFlow as its state. The state must be an immutable class or a sealed class representing different immutable states in the lifecycle of the stateful component.

## Details
Update existing stateful components to follow the rule and add automated enforcement using the project's existing architecture checks.
