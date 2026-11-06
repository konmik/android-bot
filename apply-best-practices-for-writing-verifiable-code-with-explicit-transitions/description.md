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

### Concrete examples from the component review

Use these recommendations as concrete examples when assessing and changing each area.

| Component | Recommended change | Property to verify |
| --- | --- | --- |
| Chat connection and commands | Put startup, pending commands, failure, and shutdown into one explicit transition model. Represent device cleanup as a separate phase instead of continuing to report that the chat is responding. | Sending is allowed only when ready; late replies cannot revive a closed chat; completion waits for cleanup. |
| Prompt acceptance | Move the pending message, acceptance status, previous message identities, and saved chat status into one immutable value. Make event handling return the updated value. | A rejected message returns to the composer; an accepted message appears once regardless of reply order. |
| Conversation loading | Represent unloaded, opening, loaded, and closing states explicitly. Give each opening attempt an identity carried by its completion events. | An old connection cannot replace a newer one; a queued prompt is submitted at most once. |
| Session access | Keep the existing central gate. Extract its permission decisions into pure functions. For stop and clear, reserve the operation under the gate, release it while waiting, then validate completion. | Backup, deletion, scheduled work, and user actions obey the same admission rules without holding a lock across an external reply. |
| Project coordination | Bring active mode, backup mode, deletion reservations, and selection into one private decision state. Replace the scheduled prompt's short polling loop with an explicit availability event. | Deletion and backup exclude conflicting operations; scheduled work starts only after admission. |
| Session and screen registries | Keep their central ownership. Make creation, replacement, retirement, and removal explicit operations with identity checks. | One context resolves one instance; cleanup from an old instance cannot remove its replacement. |
| Project records and folder identities | Make the repository enforce serialization itself. Model deletion as several named steps because directory removal and the two identity files can succeed separately. | Every failure leaves a defined result; concurrent changes cannot overwrite each other. |
| Shared runtime and conversation reservations | Represent running, closing, and exited sessions directly instead of inferring closing from an input stream. Make process events and shutdown deadlines controllable. | A chat remains reserved until it actually stops, including during process failure. |
| Runtime command handling and storage cleanup | Extract command admission and shutdown ordering from process startup. Supply process exit, clock, storage, and subscription operations through narrow boundaries. | Commands stop being admitted during shutdown; acquired resources are released on each failure path. |
| Scheduled tasks | Separate scheduling decisions, persistence, alarm registration, and execution. Use explicit task and run states instead of status strings. Keep run identities on every completion. | Duplicate alarms cannot duplicate a run; cancellation defeats late completion; failures between saving and registering an alarm are explored. |
| Device control ownership | Put owners, current controller, active command identities, and pending cleanup into one decision state. Treat cleanup completion as an event. | Two chats cannot control the phone together; stopped chats cannot regain control through late callbacks. |
| Device connection and automatic reconnection | Keep generation checks, but represent discovery, connection, readiness, disconnection, and disabled states explicitly. Supply discovery, transport, and retry timing separately. | An obsolete connection attempt cannot reconnect after the user disconnects. |
| Pairing | Give pairing progress one authoritative state. Currently the service owns the phase while another component publishes messages. Derive messages and notifications from the phase. | Cancel, retry, timeout, and an old notification response cannot contradict each other. |
| Hidden app displays | Combine each owner's target, connection generation, binding, and pending release into one record. Keep display allocation decisions separate from Android display resources. | User takeover permanently blocks old commands; an old expiry cannot destroy a newly acquired display. |
| Keyboard input and temporary input permission | Make input attachment, editor generation, permission expiry, and restoration decisions pure. Supply the clock and identity generation. | Expired or replaced input requests cannot type into another field; restoration occurs only for the matching attempt. |
| Screenshots | Carry display and target generation through screenshot validity checks. Separate frame freshness decisions from bitmap allocation and disposal. | Coordinates from a previous display session cannot be reused; released frames cannot become current again. |
| Provider connections and sign-in | Separate connection lifecycle, request execution, and authentication into small cooperating transition models. Preserve source and request identity checks. | Old replies cannot complete new requests; cancellation cannot submit an answer to a later sign-in prompt. |
| Provider catalogue and initial loading | Keep the catalogue's existing version checks. Make catalogue updates pure, and represent initial loading as idle, loading, loaded, failed, or closed rather than coordinating separate atomic fields. | Concurrent callers share one load; stale catalogues cannot overwrite newer choices. |
| Screen credentials and unlocking | Separate encryption and file access from the armed, reserved, and confirmed attempt protocol. Represent attempt progression explicitly. | An interrupted unlock cannot silently rearm the credential; confirmation requires the expected successful steps. |
| Search configuration | Keep validation pure. Separate catalogue loading and storage operations from configuration transitions. | The default always belongs to the configured engines; failed writes leave published settings unchanged. |
| Chat composer and saved draft | Give drafts a revision and give send, clear, and rejected-message results an operation identity. | Completion cannot erase text entered after the operation started. |
| Image picker, camera, and import | Replace scattered saved fields and import flags with a tagged request containing its identity, target chat, and temporary resource. | Late results cannot attach an image to the wrong chat; temporary files have one cleanup owner. |
| Dictation | Keep the existing phases and request matching. Separate recognition callbacks from pure transitions and tag queued text with the dictation request. | Cancelled dictation cannot insert text after a later session begins. |
| Chat opening and navigation | Represent waiting for setup, selecting, opened, failed, and departed states directly. Tag notification navigation requests. | An obsolete opening result cannot navigate after the user leaves. |
| Provider and model selection screens | Use request identities and catalogue versions consistently for queries. | An older search result cannot replace the current search. |
| Provider sign-in screen | Replace the separate saved booleans for started, authenticated, and finished with one persisted phase. | Recreation resumes the correct step without repeating authentication. |
| Provider, search, backup, credential, and project editors | Use explicit operation phases where several booleans describe progress. Capture the submitted draft and its revision. | Repeated taps start one operation; completion applies to the submitted draft. |
| Permission requests | Keep the existing explicit request phases. Separate Android permission readings from the transition function. | Duplicate callbacks cannot skip or repeat a permission request. |
| App information monitoring | Express resumed and stopped monitoring as events; keep sampling and ticks controllable. | Pausing stops updates; a late sample cannot update a replaced monitoring session. |
| Setup readiness and simple forwarding screens | Keep their existing pure state composition. | Exhaustive combinations can check exactly when setup is considered complete. |
| Background services | Keep Android callbacks thin. Feed start, stop, destruction, task completion, and timeout into a small coordinator, then execute its requested notifications, cancellations, and resource releases. | Service lifecycle events preserve task ownership and cleanup ordering; resources are released when their owning work finishes. |

### Android architecture documentation

Create `android-app-strategy/architecture/verifiable-code.md` explaining the rules for writing verifiable code. Link it from `android-app-strategy/rules.md` alongside the existing architecture documents. Explain how the rules fit the existing component graph, state ownership, gateway, registry, and service rules. Include concrete examples from this task showing an event, its permitted transition, requested actions, and the property being checked.

Document all rules identified in the review:

1. Give each piece of application state one authoritative owner. Other components observe or derive that state.
2. Publish immutable application state through one read-only StateFlow. Keep connections, jobs, locks, file handles, recognizers, bitmaps, and other runtime resources private.
3. Keep each component responsible for one cohesive capability. Keep dependencies acyclic.
4. Represent complex lifecycles with explicit states and named events. Use phases or sealed alternatives when booleans and nullable fields encode mutually exclusive situations.
5. Define which events are permitted in each state, which events are rejected, and which obsolete events leave state unchanged.
6. Express transition decisions as pure functions of current state and an event. Return the next state and requested actions without performing IO in the decision function.
7. Execute requested actions outside pure transitions. Feed success, failure, cancellation, timeout, and cleanup completion back as explicit events.
8. Keep state needed for a protocol decision together in a coherent immutable value. Avoid decisions that depend on scattered mutable fields.
9. Derive presentation and dependency state with pure projections. Use the same projection for initial state and subsequent updates. Never feed published output back into its own composition.
10. Derive redundant values, such as busy status or scheduled counts, from their authoritative source where practical. Do not maintain independent copies that can disagree.
11. Make state transitions atomic at a clearly defined boundary. A model's indivisible step must match an indivisible step in the real code.
12. Keep admission checks and reservations short and atomic. Avoid holding coordination locks while waiting for external replies; reserve under the lock and validate the matching completion afterward.
13. Define ownership and ordering when several gates coordinate work. Backup, deletion, scheduled work, and manual actions must share consistent admission rules.
14. Carry operation identities through asynchronous requests and completion events. Only the matching active operation may change its state.
15. Carry generations through replaceable connections, targets, displays, input sessions, and expiry callbacks. Reject results from an obsolete generation.
16. Give edited drafts a revision. An operation may clear or replace a draft only if it still matches the submitted revision.
17. Represent stopping, closing, and cleanup explicitly when resources remain active after cancellation is requested. Cancellation or a termination request is not completion.
18. Keep ownership reservations until the actual completion boundary confirms release. Closing a local input stream alone must not release a live conversation.
19. Give each acquired resource one cleanup owner. Make repeated cleanup safe and cover acquisition failure, partial startup, cancellation, timeout, replacement, and shutdown.
20. Match registry cleanup to the exact registered instance. Cleanup from an old instance must not remove its replacement; the same context must resolve the same live instance.
21. Make clocks, delays, scheduling, random identities, process events, discovery, transport, storage, and other external operations controllable through cohesive dependencies.
22. Use fake time or deterministic signals for verification and normal tests. Replace polling for availability with explicit state or completion events where practical.
23. Keep Android lifecycle callbacks and services thin. Translate callbacks into events; let a coordinator decide actions and let gateways perform external operations.
24. Persist one coherent lifecycle phase when restoration depends on progress. Restoration must not repeat completed authentication or execution steps.
25. Track task identity, run identity, and cancellation generation separately where needed. Duplicate delivery must not duplicate an accepted action, and a late completion must not overwrite cancellation or a newer run.
26. Separate persistence decisions from file and platform operations. Publish committed state after successful persistence and define the state left by every failure.
27. Give atomic file transactions one commit-or-rollback owner. Treat workflows spanning multiple files or directory changes as multiple explicit steps rather than assuming one atomic transaction.
28. Separate credential storage and encryption from the armed, reserved, and confirmed unlock protocol. Rearm only after the required confirmation steps.
29. Associate attachments, camera results, dictation text, and navigation results with their originating request and chat. Late results must not affect a different or replacement context.
30. Validate screenshot coordinates against the relevant owner, display geometry, and target generation. Separate frame freshness decisions from bitmap allocation and disposal.
31. Preserve source identities and catalogue versions when accepting provider results. Older replies and cached queries must not overwrite newer choices.
32. State each verified property and the user harm it prevents in plain language. Distinguish safety properties from eventual completion properties.
33. Choose the verification tool for the property: explore event orders for coordination protocols, use a code-level verifier when suitable, and use generated inputs against real code when no suitable verifier exists.
34. Run verification against real transition code where practical. Every separate model or abstraction must map its states, actions, and atomic boundaries to the implementation.
35. Keep the explored state space focused on the property. State the bounds, environment assumptions, and excluded behavior explicitly.
36. Explore relevant event orders across success, failure, cancellation, timeout, replacement, duplicate delivery, restart, and cleanup.
37. Show that every new verification can fail by introducing a deliberate violation of its guarded property. Restore the original code and confirm the expected result afterward.
38. Replay counterexamples against real code. Correct an impossible model step; report a reachable property violation as a bug. Do not weaken a property merely to obtain a pass.
39. Make checks cheap and reproducible to rerun, with a clear command and reproducible tool version.
40. Keep verification coverage aligned with implementation changes. Reassess states, event scheduling, equality or state-merging rules, assumptions, and properties when covered code changes.
41. Keep simple components simple. Pure validation, existing state composition, and forwarding screens do not need a larger transition framework when their behavior is already directly checkable.

Acceptance criteria:
- The Android architecture section contains the verifiable-code document, links to it from the architecture rules, and explains all rules above with project examples.
- Each stateful area has an explicit assessment and appropriate changes where needed.
- Complex lifecycle decisions can be exercised without real Android services, live processes, or elapsed real time.
- State ownership, permitted transitions, completion identities, and cleanup boundaries are clear.
- Verification runs reproducibly with stated properties, bounds, and assumptions.
- Existing user-visible behavior is preserved and relevant checks pass.
