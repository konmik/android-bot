# Verifiable code

## State and ownership

Give every piece of application state one authoritative owner. Give the owner one cohesive capability and keep dependencies acyclic. A [stateful component](stateful-components.md) publishes immutable application data through one read-only `StateFlow`. Keep jobs, connections, file handles, locks, recognizers, and bitmaps private.

Other components observe the owner or derive their own state with a pure projection. Use the same projection for the initial value and later updates. Use the dependencies and local inputs as the sources. Derive busy indicators and counts from their owners where practical.

A [registry](component-registries.md) resolves one live instance for each context. Match removal to the instance or registration identity before changing the registry. A cleanup callback from a retired instance leaves a replacement alone.

## Decisions and actions

Use explicit phases and named events for a complex lifecycle. Group the inputs to each decision in one immutable value. Use a sealed type or a phase when fields would otherwise encode mutually exclusive cases. Define which events the current phase accepts, which it rejects, and which belong to an obsolete operation.

Make the decision a pure function of the current state and event. Its result specifies the next state and any actions to perform. A [gateway](external-gateways.md) performs the IO outside the decision. Feed success, failure, cancellation, timeout, and cleanup completion back as events. Keep [service callbacks](services.md) thin. They translate Android callbacks into events and let the coordinator and gateways carry out the work.

Use one atomic step for each decision that must be indivisible. Match that step to the real lock, atomic update, or event callback. Reserve work and release the lock before waiting for an external reply. When the reply arrives, check the reservation before accepting it. Define how shared gates order backup, deletion, scheduled work, and user actions. See [State and concurrency](state-and-concurrency.md).

Persist one coherent phase when restoration depends on the work already completed. Restoring an authentication or execution attempt must resume at the correct step. Give an atomic write one commit-or-rollback owner. Publish state after persistence succeeds. Model writes to separate files and directory operations as separate steps with a defined result for each failure.

## Identity and release

Carry the operation identity into every asynchronous result. Carry a generation for replaceable connections, displays, input sessions, and expiry callbacks. Check the owner, display geometry, and target generation before using screenshot coordinates. Keep that decision separate from bitmap allocation and release.

Give a draft a revision. A result can clear or replace the draft only if the submitted revision still matches. Attachments, camera results, dictation text, and navigation results carry the request and chat that originated them. Provider results carry their source identity and catalogue version. Match both before applying a result that could replace newer choices.

Track the task identity, run identity, and cancellation generation separately when they have different lifetimes. Duplicate alarm delivery must leave the accepted run alone. Late completion must leave cancellation or a newer run intact.

Model stopping and cleanup as phases when resources remain active. Hold the reservation until completion establishes release. The host can close a worker's input while its conversation still belongs to that worker. Give every acquired resource one cleanup owner. Make repeated cleanup safe and account for acquisition failure, partial startup, cancellation, timeout, replacement, and shutdown.

Keep credential encryption and storage separate from the unlock attempt. Use armed, reserved, and confirmed phases. Rearm only after the required confirmation steps succeed.

## Events to check

| State and event | Permitted decision | Requested action | Property |
| --- | --- | --- | --- |
| A conversation worker receives a close request. | Mark the worker as closing and retain its reservation. | Send the close request and start its deadline. | Opening the same conversation cannot create a second writer while the worker is live. |
| A closing conversation worker exits. | Remove that worker's reservation. | Cancel its deadline and finish the host if shutdown has drained all workers. | A finished worker eventually releases the conversation for another open. |
| A scheduled alarm arrives for the current generation and due time. | Claim that occurrence once. | Persist the claim, update the alarm, and execute the claimed run. | A duplicate alarm cannot execute the same occurrence twice. |
| A scheduled run finishes after its task was cancelled. | Leave the task's current phase intact. | Release only the matching run's resources. | Cancelled work cannot overwrite the task or a newer run. |
| A provider prompt closes after another prompt replaced it. | Ignore the obsolete prompt identity. | Leave the current prompt available. | The old callback cannot clear the input for the current sign-in. |
| A released device owner receives a late command. | Reject the old owner or lease. | Return the application failure without dispatching the command. | A stopped chat cannot control the device through an old request. |
| A send completes after the user edits the draft. | Keep the new revision. | Publish the current composer state. | The user's new text survives the earlier send. |

## Protocol boundaries in the app

| Area | Where the decision lives | What to exercise |
| --- | --- | --- |
| Chat startup, prompts, and shutdown | The conversation owns startup and closing. The submission record matches the reply and transcript to the sent prompt. Device release has its own finishing phase. | Immediate and delayed replies, rejection before or after a transcript, and closure before device cleanup returns. |
| Conversation loading and commands | The project session attaches one worker. Stop and Clear enqueue while admission is held and await the reply outside it. A scheduled turn carries its worker identity. | Unloading during a command, reopening after failure, and stale completion after a replacement. |
| Projects, backups, and deletion | The repository serializes project and folder changes. The session registry coordinates deletion with archive capture. Upload uses the completed archive. | Conflicting reservations, partial deletion failure, and cancellation before the archive finishes. |
| Session and screen registries | The session registry keys the worker by folder. The screen registry also checks the registered entry before removing it. | Repeat lookup and cleanup after another instance has registered. |
| Runtime reservations and shutdown | The Android host gateway owns its process handles. The Node host keeps the conversation reserved until worker exit. | Rejected commands during shutdown, timeout before exit, and a late worker event. |
| Scheduled tasks and service | The scheduler persists a claim before execution. The run identity names the job. The service stops after its last delivery finishes. | Duplicate alarms, alarm failures, completion after cancellation, and an invalid delivery during a valid run. |
| Device ownership | The device component makes ownership decisions with an atomic lease update. Lease and job identities distinguish release from later admission. | Cancellation during a command, overlapping owners, and a backend result after release. |
| Connection and pairing | The connection tracks attempts and target generations. Pairing has its own lifecycle and matches notification replies by token. | Disconnect during discovery, completion from an old transport, and a reply from an old notification. |
| Displays, input, and screenshots | A hidden display expires by generation. Input checks the editor lease. The device backend invalidates screenshot geometry when a display or owner changes. | Takeover, replacement, expiry, and coordinates from a released frame. |
| Provider loading and authentication | The client owns the catalogue load phase. The worker matches requests to its connection and authentication replies to the active prompt. | Concurrent initial loads, timeout followed by a late reply, and cancelling a prompt before its replacement. |
| Provider selection and sign-in screens | Queries keep their source and catalogue version. Sign-in restoration reads its saved progress before starting work. | Old query results and screen recreation after successful or interrupted sign-in. |
| Credentials and unlocking | The credential store owns the persisted attempt. The unlock gateway reserves before input and confirms after checking that the device unlocked. | Cancellation after reservation, confirmation, and restart with a reserved credential. |
| Search configuration | The configuration validates choices. Its owner publishes settings after a successful store write. | Invalid default selection, failed persistence, and a catalogue loaded after another selection. |
| Drafts, attachments, and dictation | The composer matches the submitted draft before clearing it. Attachment imports carry an import revision. Queued and presented dictation carry the recognition identity. | Editing during send or clear, replacing an import, and cancelling speech after a result is queued. |
| Chat navigation | The chat route is scoped to the requested folder. The screen treats a missing launch directory as an unavailable conversation. | Setup gating, leaving a route while it opens, and selecting a different folder. |
| Editors, permissions, and monitoring | Editors own their draft and operation state. Permissions publish current platform readings. App information runs sampling under its screen lifecycle. | Repeated actions, duplicate permission callbacks, and a sample that finishes after collection stops. |
| Setup readiness and forwarding screens | Setup derives its readiness from the owning components. Simple screens project their source state directly. | Input combinations and changes from each observed source. |

## Verify the property in the implementation

State the property and the harm it prevents. A safety property rules out an outcome, such as two workers writing one conversation. A completion property says that an accepted operation eventually finishes under stated assumptions.

Supply clocks, delays, schedulers, identifiers, process events, discovery, transport, and storage through cohesive dependencies. Use deterministic events or fake time in tests. Use an availability event or completion signal when work needs to wait for admission.

Choose a check that fits the property. Explore event orders for coordination protocols. Use a code-level verifier when it can exercise the relevant semantics. Use generated inputs against real code when a verifier is unsuitable. Exercise the transition implementation wherever practical. If a separate model is needed, show how its states, actions, and indivisible steps map to production code.

State the explored bounds, environment assumptions, and excluded behavior. Include relevant orders for success, failure, cancellation, timeout, replacement, duplicate delivery, restart, and cleanup. Keep the command quick to rerun and record the tool version with the command. The [host conversation ownership check](../../.agents/skills/verify-host-session-ownership/SKILL.md) describes the bounds and assumptions for the shared Node host and includes a real-worker test command.

Introduce a deliberate violation to verify that each new check can detect the behavior it guards. Restore the code and confirm the check passes. Replay any counterexample against production code. Correct an impossible step in the model. Treat a reachable violation as a bug and keep the original property. When the implementation changes, reassess state identity, event order, atomic steps, state merging, and assumptions before relying on the result.

Keep simple components simple. Pure validation, existing state projections, and forwarding screens can exercise their behavior directly.
