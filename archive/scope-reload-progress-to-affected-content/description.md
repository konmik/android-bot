# Task name
Scope reload progress to affected content

## Task description
Review every app screen and refactor progress indicators so each one covers only the content being reloaded. Render progress above the existing content and keep that content visible throughout the reload.

## Details
Follow the state and Compose rules in `android-app-strategy/architecture/stateful-components.md`. Keep the last loaded data in the screen's state during reloads so Compose can render the content and its progress indicator together.
