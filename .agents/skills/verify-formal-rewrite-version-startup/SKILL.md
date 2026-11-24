---
name: verify-formal-rewrite-version-startup
description: Model-check the Android rewrite after changes to runtime installation, host startup, session queries, or Home state.
---

# Verify Pi session startup in the Android rewrite

## Run

From the repository root with Python 3.10 or later and Java 11 or later:

```powershell
python .agents/skills/verify-formal-rewrite-version-startup/check.py
```

Add `--mutate` to check that each scratch Kotlin change produces its expected violation and that the baseline passes afterward.

Use `/statechart` with [the model](PiSessionStartup.tla) and [the config](PiSessionStartup.cfg) to inspect a trace. For a mutation trace, set its reported flag to `FALSE` in a scratch copy of the config. Replay a baseline violation against the code. Report the bug if each step is possible. Correct the model and rerun if a step is impossible.

## Properties

- `SessionWaitsForPi`. Home shows session details only after installation succeeds and a successful `get_state` response with the matching ID decodes into session state.
- `UnavailableFollowsFailure`. Home shows unavailable only after an installation, startup, or query failure, or after the Pi process exits.
- `CompletedStartupLeadsToSession`. Once the Pi process launches, Home eventually shows session details if the modeled host, RPC, and UI steps are scheduled and no failure occurs.
- `HostUnavailableClearsHome`. When the host publishes `Unavailable`, Home eventually shows unavailable and stays there. A late successful reply cannot restore the session details.

The model covers one installation, one Pi process launch, one session query, and one active Home screen. The host publishes `Running` after launching the process. The RPC connection can start `get_state` at that point. The model separates starting the request, writing it, accepting a matching reply, and decoding its payload.

The model abstracts pipe errors, timeouts, and payload decoding as outcomes. Mutation cases include malformed output and rejected or unrelated replies carrying decodable data. A blank session ID can decode successfully. Home combines the one query result with the host's current state. Review pipe cancellation, timeout enforcement, serialization, and Android scheduling in the source.

## Coverage

Use commit `8ede67fc42ffa8a2fdd1996f2f194753c5a93f19` as the comparison base for these paths. Include staged and unstaged edits. The runner reads selected source expressions and render arguments. Review the rest of the model's mapping against the diff.

Under `rewrite/src/main/kotlin/com/zoffl/mybot/app/`:

- `gateway/PiRuntimeInstaller.kt`. `install` and publication of installation results.
- `gateway/PiHost.kt`. Runtime and process lifecycle, pipe ownership, and publication of process status.
- `gateway/PiRpcConnection.kt`. Wait for the process to run, serialize requests, and validate replies.
- `gateway/PiGateway.kt`. `getSessionState` requests a typed session reply.
- `gateway/ProotInvocation.kt`. `piHostInvocation` uses the selected runtime root and bundled entry point.
- `di/AppModule.kt` and `util/AppDispatchers.kt`. Host sharing and scheduling.
- `util/AppJson.kt` and `util/Result.kt`. Reply decoding and failure handling.
- `MainActivity.kt`, `ui/AppNavigation.kt`, and `ui/home/{HomeDestination,HomeViewModel,HomeScreen}.kt`. Home entry, session read, state collection, and rendering.

Review `rewrite/build.gradle.kts` for runtime packaging, `rewrite/src/main/runtime/pi-host.mjs` for in-memory session creation and RPC startup, and `rewrite/src/main/res/values/strings.xml` for the Home labels.

Use `/maintain-formal-verification-skill` after covered changes that skipped this review. Advance the comparison base to a commit that contains the reviewed implementation after the mutation run passes.
