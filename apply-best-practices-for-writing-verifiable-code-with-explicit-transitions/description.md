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

Acceptance criteria:
- Each stateful area has an explicit assessment and appropriate changes where needed.
- Complex lifecycle decisions can be exercised without real Android services, live processes, or elapsed real time.
- State ownership, permitted transitions, completion identities, and cleanup boundaries are clear.
- Verification runs reproducibly with stated properties, bounds, and assumptions.
- Existing user-visible behavior is preserved and relevant checks pass.
