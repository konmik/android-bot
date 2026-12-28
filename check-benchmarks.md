# Check Benchmarks

Reduced `checkAll` from **36 checks** to **13 checks**, migrated **35 test files (176 tests)** from emulator to Robolectric, parallelized `:checkSource` and `:checkStrategyTests`, parallelized Qodana's two passes, tuned Gradle/Lint heaps, disabled animations for connected tests, and skipped redundant `UiAutomation` calls in `ExactAlarmAccessRule`.

| # | Check | Before | After | Speedup | Result |
|---|---|---|---|---|---|
| 1 | `:checkSource` (15 source checks) | 1m 52.8s (15 tasks) | 4.0s | 28.2x | Passed |
| 2 | `:androidApp:lintDebug` (replaces debug+release lint) | 6m 22.0s (2 tasks) | 46.9s | 8.1x | Passed |
| 3 | `:checkStrategyTests` (193 Python tests) | 13.9s (2 tasks) | 3.4s | 4.1x | Passed |
| 4 | `:androidApp:testDebugUnitTest` (1,379 tests, incl. 176 Robolectric) | 2m 32.2s (3 tasks) | 54.6s | 2.8x | Passed |
| 5 | `:androidApp:connectedDebugAndroidTest` | >8m 15s (crashed) | 4m 18.4s | >1.9x | Passed |
| 6 | `:checkInspections` (Qodana) | 10m 28.7s | ~5m 0s (parallel) | ~2.1x | Passed |
| 7 | `:coverageCompatibility:test` | 6.8s | 4.0s | 1.7x | Passed |
| 8 | `:androidApp:assembleRelease` | 53.5s | 33.8s | 1.6x | Passed |
| 9 | `:checkRuntimeTests` | 5.1s | 3.3s | 1.5x | Passed |
| 10 | `:androidApp:assembleDebug` | 5.4s | 3.8s | 1.4x | Passed |
| 11 | `:androidApp:connectedSlowAndroidTest` | >12m (crashed at 50/84) | 12m 19.1s (84/84 tests) | - | Passed |
| 12 | `:appCoverageVerification` | - | 8.5s | - | Passed |
| 13 | `:checkCrap` | - | 1.7s | - | Passed |
