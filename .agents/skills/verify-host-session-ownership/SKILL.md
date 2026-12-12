---
name: verify-host-session-ownership
description: Verify conversation ownership and admission after changing the shared Node host's open, close, worker exit, failure, or shutdown handling.
---

# Verify host session ownership

A conversation has at most one live session, including while its previous session closes. The host starts no sessions after shutdown begins, sends no commands to a closing session, and calls close on each session at most once.

Harm: Overlapping sessions can write the same conversation storage and lose or corrupt chat history.

Run from the repository root with Node.js 24.22.1:

```powershell
node --experimental-vm-modules --disable-warning=ExperimentalWarning .agents/skills/verify-host-session-ownership/check.mjs
```

A PASS means every reachable state in the bounds below satisfies these properties. A FAIL exits with status 1 and prints a shortest event sequence that violates a property. Resolve other errors before interpreting the result.

## Coverage and synchronization

Sync commit: `8ede67fc42ffa8a2fdd1996f2f194753c5a93f19`.

Read these functions before interpreting a result or moving the sync commit:

| Code | What the check covers |
| --- | --- |
| `scripts/runtime/environment/host.mjs`: `createHost`, `openConversationSession`, `openSettingsSession` | A shared reservation for conversation and settings opens in one Node process. Closing holds the reservation until the session's async close settles. |
| `scripts/runtime/environment/durable.mjs`: `openConversation` | Conversation sessions pass an explicit `sessionDir` and per-session `shellEnv`, and wait for queued commands and durable storage before finishing close. |
| `scripts/runtime/environment/settings.mjs`: `createSettingsSession` | Settings run in-process under the same host reservation and cancel active refresh and login attempts on close. |

The checker executes the current host module through Node's VM module loader. It uses Node built-ins.

Compare all listed files against the sync commit, including uncommitted changes. Review worker edits against the environment assumptions. Advance the sync commit after the checker and self-test pass against the reviewed code.

## Bounds and assumptions

- Two valid session IDs and at most two session starts per ID. Both conversation and settings opens are attempted whenever the start bound permits them, including for an already reserved ID. After open, the two session types share the same simulated close and event contract because the host handles them identically.
- Breadth-first search explores the full reachable graph within those bounds, without a path-length cutoff. States with identical host session entries, session lifetimes, closing flags, close counts, shutdown status, and completion status are merged.
- Each host callback runs to completion and microtasks flush before the next event. Promise completion is observed after each event.
- Choices include opening, closing, and sending a command for either ID, host input ending, `host.close()`, session `fail()`, ordinary session output, fatal session output, and each pending async `close()` resolving or rejecting. Buffered input lines can arrive after shutdown begins. The run must reach four session starts and two sessions for different IDs running together before it can report PASS.
- Session construction succeeds. Each simulated session remains live until its async `close()` settles. UUIDs, directories, owners, and workspace arguments use fixed representatives.
- The checker substitutes `readline` and passes a controlled `openSession` factory. It inspects the host's actual session Map solely to identify equivalent states. If the host adds hidden state or asynchronous callbacks, extend the state key and event scheduler before trusting a pass.
- This verifies the host's ownership protocol within those bounds. It does not verify storage implementations, Kotlin reservations, Android process death, stream backpressure, write or constructor failures, provider calls, phone control, arbitrary message inputs, or eventual shutdown. It is not a proof for arbitrary conversation counts or restart counts.

Async `close()` settlement marks the end of the session lifetime. Readline can still emit buffered lines after close. [Node readline close](https://nodejs.org/api/readline.html#rlclose).

## Read failures

Replay the printed steps against `createHost` in order. For example: open a conversation, close it, reopen it before the original session's `close()` settles. Reopening must be rejected until `close()` releases the session ID.

If the source now permits that sequence, retain the finding and report the overlapping sessions. Do not weaken the invariant or change product code as part of verification. If the sequence requires an impossible Node event or state merging erased a meaningful distinction, correct the scheduler or key and rerun. Intended changes to the protocol require updating the coverage and assumptions, then rerunning the mutation check below.

## Confirm the checker detects a real break

Run the mutation checks:

```powershell
node .agents/skills/verify-host-session-ownership/self-test.mjs
```

The self-test passes mutated source directly to the checker and verifies that the host file stays byte-for-byte identical. It must catch duplicate opens, a settings open bypassing the reservation, early release before close completes, an open after shutdown, a command sent after close, and a duplicate close request. Require a counterexample for each mutation and a final PASS on the current host.

Also run the existing host integration tests to check the mocked event boundary:

```powershell
node --test tests/runtime/environment_host.test.mjs
```

Use `/maintain-formal-verification-skill` when covered changes were made without checking this skill and its environment assumptions.
