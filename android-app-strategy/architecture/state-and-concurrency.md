# State and concurrency

Use these rules with the [stateful component rules](stateful-components.md) and [external gateway rules](external-gateways.md).

## Atomic updates

- Keep `MutableStateFlow.update` lambdas pure. They can run more than once.
- Capture immutable operation inputs before the update. Keep IO, callbacks, coroutine launches, ID generation, and external mutations outside it.
- Make `Update` delegate directly to `update`. Do not add locks around it.
- Use `update` by default. Use `getAndUpdate` when the previous value is needed, or `updateAndGet` when the replacement value is needed.
- Treat returned snapshots as snapshots. Another coroutine can change state immediately after an atomic update.
- Do not treat multiple updates or an update followed by IO as one atomic operation.

## Ordering and suspension

- Define required ordering from callers and specifications before choosing a coordination mechanism.
- Give shared IO that requires ordering one owner, such as one writer for a byte stream.
- Do not use a dispatcher with parallelism limited to one as a lock across suspension. Another coroutine can run while an operation is suspended.
- If competing operations must be excluded, record that condition before suspension. Define how success, failure, and cancellation release it.
- After suspension, reject stale results when closure or a newer operation has invalidated them.
- Do not assume `merge` establishes chronological order between independent event producers.

## State and event delivery

- Use `StateFlow` for current facts. A slow collector can skip intermediate values, so do not depend on observing every transition to execute required work.
- Add an event stream or queue only when the contract requires one. Define its delivery, replay, buffering, and overflow behavior.
- Subscribe to a hot response stream before sending a request that can receive an immediate reply.
- Match responses against the outstanding request's identity and expected type.
- Ensure response waits end when the owner fails or closes.

## Completion and cancellation

- State whether an operation's result means acceptance or completed work. Finish required cleanup and state publication before reporting completion.
- Prefer suspending operations and Flow APIs over custom continuations, waiter registries, or passing `Deferred` objects between components.
- Assign background work to the scope of its owner. If accepted work must survive cancellation of its caller, keep the work and its deadline in the owner's scope.
- Use a supervisor only when sibling operations should survive a child's failure. Handle that failure explicitly.
- Preserve coroutine cancellation. Do not convert `CancellationException` into an ordinary operation failure.
- Distinguish requesting shutdown from waiting for owned work and resource release to finish.

## Resource and failure handling

- Keep acquisition, use, and release with one owner. Use `use` or `try` with `finally` for release.
- Make cleanup idempotent when multiple exit paths can reach the same resource.
- Run blocking IO on an appropriate injected dispatcher. Use the API's cancellation or closure mechanism when coroutine cancellation cannot unblock it.
- Keep `NonCancellable` limited to required cleanup. Account for resources acquired during cancellation so they cannot escape release.
- Define which failures are recoverable and which end the lifecycle. Prevent delayed results from reviving terminal state.
- Preserve the failure that caused termination when later cleanup errors occur.
- Bound diagnostic buffers explicitly.
