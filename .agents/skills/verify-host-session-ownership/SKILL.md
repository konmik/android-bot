---
name: verify-host-session-ownership
description: Verify exclusive conversation ownership after changing the shared Node host's open, close, worker exit, failure, or shutdown handling.
---

# Verify host session ownership

Property: A conversation has at most one live worker, including while its previous worker closes.

Harm: Overlapping workers can write the same conversation storage and lose or corrupt chat history.

Run from the repository root with Node.js 24.22.1:

```powershell
node --experimental-vm-modules --disable-warning=ExperimentalWarning .agents/skills/verify-host-session-ownership/check.mjs
```

A PASS means every reachable state in the bounds below satisfied exclusive ownership. A FAIL exits with status 1 and prints a shortest sequence of environment events leading to overlapping workers. Other errors mean the check did not complete; fix those before interpreting the result.

## Coverage and synchronization

Sync commit: `76bad6e7d6029b808921517f418833e6870d7979`.

Read these functions before interpreting a result or moving the sync commit:

| Code | What the check covers |
| --- | --- |
| `scripts/runtime/environment/host.mjs`: `createHost`, `closeSession`, `finish` | Session reservation, graceful close, forced termination scheduling, and host shutdown |
| The host's `lines.on("line")` callback | Duplicate open rejection, close requests, and rejection after shutdown |
| The host's worker stdout, error, and exit callbacks | Invalid output, fatal output, worker failure, and releasing the reservation on exit |
| `scripts/runtime/environment/worker.mjs`: `close`, initialization callback | Context for the promise: close waits for queued commands and `durable.close()`, while storage is rooted in `PI_CODING_AGENT_DIR` |

The checker executes the complete current host module through Node's VM module loader. It does not copy its decisions into a separate model. Node built-ins supply the VM and events; there are no package dependencies. This costs less to maintain than a separate TLA+ model for this small event-driven module and ensures host edits affect the check immediately.

Compare covered files against the sync commit with `git diff 76bad6e7d6029b808921517f418833e6870d7979 -- scripts/runtime/environment/host.mjs scripts/runtime/environment/worker.mjs`. Read uncommitted changes too. Move the sync commit forward only after confirming that the checker still describes the code at the new commit. Changes to worker behavior require reviewing the environment assumptions even though worker code is not executed.

## Bounds and assumptions

- Two valid conversation IDs and at most two worker starts per conversation. Duplicate opens are still attempted whenever the start bound permits them.
- Breadth-first search explores the full reachable graph within those bounds, without a path-length cutoff. States with identical host session entries, worker lifetimes, stream-end flags, termination requests, shutdown status, completion status, and timers are merged.
- Each host event callback runs to completion before the next event. This matches these synchronous callbacks on Node's parent event loop. Promise completion is observed after each event.
- Choices include opening, closing, and sending a prompt to either conversation, host input ending, `host.close()`, worker exit, worker error, ordinary worker output, malformed worker output, fatal worker output, and each pending close timeout firing. Repeated events that leave state unchanged are checked and merged. The run must reach four worker starts and two different conversations running together before it can report PASS.
- Worker construction succeeds. Worker stdin writes succeed. Each mock worker remains live until its exit event, including after stdin ends or termination is requested. No worker events occur after its exit. UUIDs, directories, owners, and workspace arguments use fixed representatives.
- The checker substitutes Worker, readline interfaces, and timers. It controls their events rather than running worker threads or waiting five seconds. It inspects the host's actual session Map solely to identify equivalent states. If the host adds hidden state or asynchronous callbacks, extend the state key and event scheduler before trusting a pass.
- This verifies the host's ownership protocol within those bounds. It does not verify the worker's storage implementation, Kotlin reservations, Android process death, stream backpressure, write or constructor failures, provider calls, phone control, arbitrary message inputs, or eventual shutdown. It is not a proof for arbitrary conversation counts or restart counts.

Node guarantees that a worker has stopped when its exit event is emitted; the environment uses that boundary: [Node Worker exit documentation](https://nodejs.org/docs/v24.22.1/api/worker_threads.html#event-exit).

## Read failures

Replay the printed steps against `createHost` in order. For example: open a conversation, close it, reopen it before the original worker exits. Reopening must be rejected until exit releases the session ID. A timeout requesting termination is not an exit.

If the source now permits that sequence, retain the finding and report the overlapping workers. Do not weaken the invariant or change product code as part of verification. If the sequence requires an impossible Node event or state merging erased a meaningful distinction, correct the scheduler or key and rerun. Intended changes to the protocol require updating the coverage and assumptions, then rerunning the mutation check below.

## Confirm the checker detects a real break

Run this with no concurrent edits to the host:

```powershell
node .agents/skills/verify-host-session-ownership/self-test.mjs
```

This first requires the current host to pass. It temporarily removes duplicate-open rejection, checks for an ownership failure, then temporarily releases a closing session before worker exit and checks again. It restores the exact original bytes in a finally block and requires the restored host to pass. An externally killed process can interrupt restoration; inspect the host diff after an interrupted run.

The first mutation must produce two opens of one conversation. The second must produce open, close, and reopen before exit. Both must fail because two workers remain live. The self-test must print both counterexamples and the final PASS; otherwise this skill is not validated.

Also run the existing real-worker integration tests to check the mocked event boundary:

```powershell
node --test tests/runtime/environment_host.test.mjs
```

Use `/maintain-formal-verification-skill` when covered changes were made without checking this skill and its environment assumptions.
