---
name: verify-host-session-ownership
description: Verify conversation ownership and admission after changing the shared Node host's open, close, worker exit, failure, or shutdown handling.
---

# Verify host session ownership

A conversation has at most one live worker, including while its previous worker closes. The host starts no workers after shutdown begins, sends no commands to a closing worker, and sends each worker at most one close request.

Harm: Overlapping workers can write the same conversation storage and lose or corrupt chat history.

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
| `scripts/runtime/environment/host.mjs`: `createHost`, `transitionSession`, `dispatch`, `finish` | A shared reservation for conversation and settings opens. The dispatcher applies close and timeout actions and releases the reservation on worker exit. |
| The host's input, worker stdout, error, and exit callbacks | Command and open admission, both shutdown entry points, malformed and fatal output, worker failure, and exit. |
| `scripts/runtime/environment/worker.mjs`: `runWorker`, and `scripts/runtime/environment/durable.mjs`: `openConversation` | Conversation workers wait for queued commands and close command handling and durable storage before graceful exit. The storage path is rooted in `PI_CODING_AGENT_DIR`. |
| `scripts/runtime/environment/settings-worker.mjs`: `runSettingsWorker` | Settings use a dedicated worker entry point and the same host reservation. |

The checker executes the current host module through Node's VM module loader. It uses Node built-ins.

Compare all listed files against the sync commit, including uncommitted changes. Review worker edits against the environment assumptions. Advance the sync commit after the checker and self-test pass against the reviewed code.

## Bounds and assumptions

- Two valid session IDs and at most two worker starts per ID. Both conversation and settings opens are attempted whenever the start bound permits them, including for an already reserved ID. After construction, the two worker types use the same simulated events because the host handles them identically.
- Breadth-first search explores the full reachable graph within those bounds, without a path-length cutoff. States with identical host session entries, worker lifetimes, stream-end flags, termination requests, shutdown status, completion status, and timers are merged.
- Each host event callback runs to completion before the next event. This matches these synchronous callbacks on Node's parent event loop. Promise completion is observed after each event.
- Choices include opening, closing, and sending a prompt for either ID, host input ending, `host.close()`, worker exit, worker error, ordinary worker output, malformed worker output, fatal worker output, and each pending close timeout firing. Buffered input lines can arrive after shutdown begins. The run must reach four worker starts and two workers for different IDs running together before it can report PASS.
- Worker construction succeeds. Worker stdin writes succeed. Each mock worker remains live until its exit event, including after stdin ends or termination is requested. No worker events occur after its exit. UUIDs, directories, owners, and workspace arguments use fixed representatives.
- The checker substitutes Worker, readline interfaces, and timers. It controls their events rather than running worker threads or waiting five seconds. It inspects the host's actual session Map solely to identify equivalent states. If the host adds hidden state or asynchronous callbacks, extend the state key and event scheduler before trusting a pass.
- This verifies the host's ownership protocol within those bounds. It does not verify the worker's storage implementation, Kotlin reservations, Android process death, stream backpressure, write or constructor failures, provider calls, phone control, arbitrary message inputs, or eventual shutdown. It is not a proof for arbitrary conversation counts or restart counts.

Worker exit marks the end of the worker lifetime. Readline can still emit buffered lines after close. [Node Worker exit](https://nodejs.org/api/worker_threads.html#event-exit) and [Node readline close](https://nodejs.org/api/readline.html#rlclose).

## Read failures

Replay the printed steps against `createHost` in order. For example: open a conversation, close it, reopen it before the original worker exits. Reopening must be rejected until exit releases the session ID. A timeout requesting termination is not an exit.

If the source now permits that sequence, retain the finding and report the overlapping workers. Do not weaken the invariant or change product code as part of verification. If the sequence requires an impossible Node event or state merging erased a meaningful distinction, correct the scheduler or key and rerun. Intended changes to the protocol require updating the coverage and assumptions, then rerunning the mutation check below.

## Confirm the checker detects a real break

Run the mutation checks:

```powershell
node .agents/skills/verify-host-session-ownership/self-test.mjs
```

The self-test passes mutated source directly to the checker and verifies that the host file stays byte-for-byte identical. It must catch duplicate opens, a settings open bypassing the reservation, early release on close or timeout, an open after shutdown, a command sent after close, and a duplicate close request. Require a counterexample for each mutation and a final PASS on the current host.

Also run the existing real-worker integration tests to check the mocked event boundary:

```powershell
node --test tests/runtime/environment_host.test.mjs
```

Use `/maintain-formal-verification-skill` when covered changes were made without checking this skill and its environment assumptions.
