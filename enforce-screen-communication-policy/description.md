# Task name
Enforce screen communication policy

## Task description
Screens can only communicate with each other through:

- Destination objects to pass arguments.
- Services to coordinate background tasks that outlive a single screen.
- Repositories to keep caches that outlive a single screen.
- AppState to keep global application state.

There must be no other reasons for communication between screens. Any communication outside these purposes is a misalignment of requirements, and such code must be deleted.

## Details
Review existing communication between screens against these allowed purposes and enforce the policy. Delete code that serves communication outside these purposes.
