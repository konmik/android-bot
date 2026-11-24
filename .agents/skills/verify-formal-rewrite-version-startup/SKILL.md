---
name: verify-formal-rewrite-version-startup
description: Model-check when the Android rewrite shows Pi's version after changes to runtime installation, the startup get_state handshake, or Home state.
---

# Formally verify rewrite version startup

## Run

From the repository root with Python 3.10 or later and Java 11 or later:

```powershell
python .agents/skills/verify-formal-rewrite-version-startup/check.py
```

Add `--mutate` to check that each scratch Kotlin change produces its expected violation and that the baseline passes afterward.

Read each result with `/statechart` using [the model](PiVersionStartup.tla) and [the config](PiVersionStartup.cfg). For a mutation trace, set its reported flag to `FALSE` in a scratch copy of the config. Replay each violation against the code. Report it if the code permits each step. If a step is impossible, correct the model and rerun.

## Properties

- `VersionWaitsForPi`. Home shows a nonblank version only after the runtime is ready and Pi sends a successful `get_state` response with the startup ID.
- `UnavailableFollowsFailure`. Home shows unavailable only after an installation or startup failure, or after Pi stops.
- `CompletedStartupLeadsToVersion`. With a valid version and confirmed startup, Home eventually shows the version if Pi keeps running and the gateway and Home steps get scheduled.

The model covers one installation, one launch, and one active Home screen. The version read takes the first terminal gateway state it observes. Pi can stop before Home observes `Ready` or after Home has captured the version.

## Coverage

Compare the working tree for these paths against sync commit `47fa0b9a2181e4f7293f5332a215355426111861`. The runner reads selected Kotlin guards. Use the diff to review the rest of the model's mapping.

Under `rewrite/src/main/kotlin/com/zoffl/mybot/app/`:

- `gateway/PiRuntimeInstaller.kt`. `install` and publication of installation results.
- `gateway/PiGateway.kt`. `runPiUntilExit`, `awaitStartup`, `readVersion`, and publication of process failure or exit.
- `gateway/ProotInvocation.kt`. `piHostInvocation` uses the selected runtime root and bundled entry point.
- `di/AppModule.kt` and `ui/home/{HomeViewModel,HomeScreen}.kt`. Gateway sharing, version read, Home state collection, and rendering.

Also review `rewrite/build.gradle.kts` (`prepareEnvironment`) and `rewrite/src/main/runtime/pi-host.mjs` (version emission and RPC startup).

Use `/maintain-formal-verification-skill` after covered changes that skipped this review. Advance the sync commit once the model matches the new commit and the mutation run passes.
