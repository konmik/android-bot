# Task name
Centralize global data in AppState

## Task description
Create an immutable AppState data class and keep it in AppStateService. Store global data, such as changingProject, as properties of AppState. Inject AppStateService and subscribe to its StateFlow where each value is needed.

Inspect all variables that affect more than one screen and move them into AppState. The goal is to reduce the number of parameters passed around.

Add a concise rule to AGENTS.md requiring global data to be placed in AppState.

## Details
