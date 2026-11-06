# Task name
Apply best practices for writing verifiable code with explicit transitions

## Task description
Apply best practices for writing verifiable code across MyPrivateBot's stateful components, using explicit state transitions to make their behavior easier to verify.

## Details
Review stateful components in the Android app and bundled runtime, including private coordination state in gateways, services, registries, and screen models.

Keep each piece of state under one authoritative owner. For complex protocols, represent the current state and incoming events explicitly. Separate pure transition decisions from IO and resource management: a transition determines the next state and requested actions; action results arrive as events. Keep resource handles private and publish immutable application state through the existing state contract.

Prioritize chat startup and shutdown, scheduled tasks, device ownership, and provider sign-in. Cover project selection, deletion and backup coordination; runtime reservations; pairing and reconnection; hidden displays; keyboard input and screenshot validity; credentials and unlocking; search settings; drafts, attachments and dictation; permission requests; monitoring; and background service coordination.

Use explicit phases where booleans or nullable fields encode a lifecycle. Carry operation identities and generations through asynchronous results so obsolete callbacks cannot update a replacement operation. Keep admission decisions short and atomic; avoid holding coordination locks while waiting for external replies. Preserve real atomic boundaries when modeling concurrency.

Make time, scheduling, identity generation, process events, and external operations controllable through cohesive dependencies. Keep derived state pure and avoid duplicating authoritative state. Use the same state projection for initialization and subsequent updates. Keep simple components simple.

Validate properties against the real transition code wherever practical. Explore event orders including success, failure, cancellation, timeout, replacement, and cleanup. Include properties that prevent duplicate conversation ownership, duplicate scheduled execution, commands after device release, stale provider results, loss of newly edited drafts, and attachments or dictation reaching the wrong chat. Show that each new verification detects a deliberate violation and that restored code passes. Keep the existing conversation ownership verification accurate.

Acceptance criteria:
- Each stateful area has an explicit assessment and appropriate changes where needed.
- Complex lifecycle decisions can be exercised without real Android services, live processes, or elapsed real time.
- State ownership, permitted transitions, completion identities, and cleanup boundaries are clear.
- Verification runs reproducibly with stated properties, bounds, and assumptions.
- Existing user-visible behavior is preserved and relevant checks pass.
