# Task name
Replace synchronized through state and coroutine restructuring

## Task description
Replace synchronized across the entire app by restructuring state and coroutines. Use Kotlin synchronization primitives such as Mutex only as a last resort.

The preferred outcome is to group state into immutable structures and update it atomically inside the update block of the mutable state flow. Control mutability and ownership so race conditions do not arise.

Allow synchronized only in rare, highly focused operations. It must not be the default answer to race conditions.

## Details
- This is an architecture modification task. Use the ia skill to supplement the work.
- Review synchronized blocks and @Synchronized methods throughout the app, including lifecycle handling, callbacks, resource access, and related tests.
- Give mutable state and runtime resources clear owners. Use coroutine request processing where sequential ownership suits the operation.
- Publish immutable state through each component's single read-only StateFlow. Keep runtime resources private.
- Use MutableStateFlow.update for atomic immutable state transitions. Keep its transformation free of IO and other side effects because it can be evaluated more than once.
- Coordinate resource operations through their owner; publishing state alone does not serialize those operations.
- A coroutine that owns a resource must complete each operation before processing the next command, including across suspension points. Do not launch overlapping operations on the owned resource. If independent work runs concurrently, return its result as a command to the owner and check that it still applies before updating state or resources.
- Preserve cancellation, request ordering, cleanup, and lifecycle behavior when restructuring concurrency.
- Use Mutex only where restructuring ownership and state cannot reasonably provide the required coordination. Keep any remaining synchronized operations narrowly scoped.
- Verify competing requests, cancellation, and shutdown with deterministic tests for affected behavior.
