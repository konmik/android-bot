---
name: verify-formal-rewrite-version-startup
description: Model-check the Android rewrite after changes to runtime installation, host readiness, session queries, or Home state.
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

- `SessionWaitsForPi`. Home shows session details after the host announces readiness and a successful `get_state` reply with the query ID decodes to a session with a nonblank ID.
- `UnavailableFollowsFailure`. Home shows unavailable after a runtime installation, startup, or query failure, or after Pi stops.
- `CompletedStartupLeadsToSession`. Once the host announces readiness, Home eventually shows the session if the lifecycle, query, and rendering steps run without failure.

The model covers one installation, one Pi process launch, one session query, and one active Home screen. The query waits for gateway readiness and has its own reply. Pi can stop before the query, while it is in flight, or after Home captures the result.

The model abstracts JSON decoding and timeouts as failure outcomes. Mutation cases include rejected or unrelated envelopes carrying decodable data to isolate each filter. The model tracks whether the session ID is valid. Review query serialization, cancellation, optional fields, and Android scheduling in the code.

## Coverage

Compare the working tree for these paths against sync commit `c8cb5e7bacfc4a73c72a34d965d74b95835e0326`. Include local changes. The runner reads selected Kotlin guards and render arguments. Use the diff to review the rest of the model's mapping.

Under `rewrite/src/main/kotlin/com/zoffl/mybot/app/`:

- `gateway/PiRuntimeInstaller.kt`. `install` and publication of installation results.
- `gateway/PiGateway.kt`. `runPiUntilExit`, `awaitStartup`, `getSessionState`, `requestSessionState`, and publication of process failure or exit.
- `gateway/ProotInvocation.kt`. `piHostInvocation` uses the selected runtime root and bundled entry point.
- `di/AppModule.kt` and `util/AppDispatchers.kt`. Gateway sharing and scheduling.
- `MainActivity.kt`, `ui/AppNavigation.kt`, and `ui/home/{HomeDestination,HomeViewModel,HomeScreen}.kt`. Home entry, session read, state collection, and rendering.

Review `rewrite/build.gradle.kts` for runtime packaging, `rewrite/src/main/runtime/pi-host.mjs` for in-memory session creation and the readiness signal, and `rewrite/src/main/res/values/strings.xml` for the Home labels.

Use `/maintain-formal-verification-skill` after covered changes that skipped this review. Advance the sync commit once the model matches the new commit and the mutation run passes.
