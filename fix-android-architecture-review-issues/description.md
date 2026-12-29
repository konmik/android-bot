# Task name
Fix Android architecture review issues

## Task description
Fix the Android architecture and concurrency issues found during the review of the device, settings, and hidden-apps components.

## Details
Scope reviewed:
- `androidApp/src/main/kotlin/com/zoffl/android/bot/stateful/device/*`
- `androidApp/src/main/kotlin/com/zoffl/android/bot/stateful/settings/*`
- `androidApp/src/main/kotlin/com/zoffl/android/bot/gateway/device/HiddenApps.kt`

Issues found:
1. `stateful/device/AdbAuthorizationTimeout.kt`: extra mutable variables (`observerLock`, `observerJob`), unhandled `SupervisorJob`, stale `refresh()` result can overwrite newer state.
2. `stateful/device/AdbConnection.kt`: same-generation stale `AdbTransport` event can overwrite newer state in `applyStatus`, redundant/unhandled `SupervisorJob`, missing `finally` status sync on cancellation in `disconnectTransport()`.
3. `stateful/device/AdbInputSession.kt`: actions modeled as data (`ActiveInputOperation`, `PendingKeyboardRecovery`) in `StateFlow`, extra mutable variables and manual `pendingReply` waiter channel, dual `connection.state` collectors with conflation bug on `wasConnected`, reading `state.value` after `update` instead of `updateAndGet`, lambda invoked inside `update`, and channel leak before `try/finally` in `runOperation`.
4. `stateful/device/AdbPairing.kt`: duplicate `StateFlow` and duplicated dependency snapshots in `PairingRecord` overwritten by stale `.state.value` reads, `pairAndConnect` allows overlapping active operations instead of restricting to `Waiting`, unhandled `SupervisorJob`.
5. `stateful/device/AdbSetup.kt`: published `state` fed back into its own `combine` (`init`, `awaitConnection`), extra mutable variables and multiple responsibilities, stale `connect()`/`enableAutoConnect()` races with `disconnect()` and returns false success, auto-discovery collector exits permanently on any `Exception`.
6. `stateful/device/DeviceControl.kt`: manual `syncState()` overwrites `combine`-derived state with stale snapshots, extra mutable variables and multiple responsibilities, race overwriting `activeCleanup` allows overlapping cleanup and new `acquire()`, locking around `stateful.update` (`leases.setActiveOperationLease`), unhandled `SupervisorJob` failures, fire-and-forget `stop()`, and manual `@Volatile` result shuttling in `BatchRunState`.
7. `stateful/device/DeviceControlLeases.kt`: reading `state.value` before/after `stateful.update` instead of `getAndUpdate`/`updateAndGet`, action enum (`DeviceOwnerReleaseAction`) used for dispatch, internal coordination tokens (`invalidationToken`, `releaseToken`, `leaseSequence`, `activeOperationLeaseId`) leaked in published state.
8. `stateful/device/VirtualScreenPreview.kt`: published `state` fed back into its own `combine`, stale `connection.state.value` snapshots in `toggle()` and `previewEvents`, unhandled `SupervisorJob` and multiple responsibilities.
9. `stateful/device/VirtualScreenSettings.kt`: `mutableState` fed back into its own `combine`, extra `policyLock` variable and multiple responsibilities, timeout throws `CancellationException` into un-cancelled caller, `ensureLoaded()` silently collapses read error to `false`, unhandled `SupervisorJob`, and mutable `var result` shuttling.
10. `stateful/settings/BackupSettings.kt`: stale `load()`/`save()` overwrites newer `mutableState` because updates run outside `operations` lock, extra mutex variables alongside `mutableState`, split lock ownership (`saveGate.tryLock()` vs `unlock()` in launched job), timeout throws `CancellationException` into un-cancelled caller, unhandled `SupervisorJob`, and mutable `var result` shuttling.
11. `stateful/settings/ProviderAuthentication.kt`: unbounded `NonCancellable` cleanup in `previewPrompt()` can trigger a new host reconnect during cancellation, manual `Channel` race depending on `StateFlow` transitions in `previewPrompt()`, unhandled `SupervisorJob`, non-atomic disconnect check and silent `Result.Success` in `submitAnswer()`.
12. `stateful/settings/ProviderModelsClient.kt`: fire-and-forget `close()` returns before cleanup finishes.
13. `stateful/settings/ProviderSessionCoordinator.kt`: exposes second public flow (`authEvents` with `DROP_OLDEST`) alongside `state`, many extra mutable variables and overloaded responsibilities, own `internals` fed back into `combine` (`idleJob`), stale RPC results returned as `Result.Success` when `catalogVersion` advanced, custom `ActiveLoad` waiter holder throwing `CancellationException` into un-cancelled callers, fire-and-forget `close()` and unhandled `SupervisorJob`, transient false `connected = true` in `activateConnectedOwner()`.
14. `stateful/settings/ScreenCredentials.kt`: extra `operations` mutex alongside `mutableState`, timeout throws `CancellationException` into un-cancelled caller, unhandled `SupervisorJob`, and mutable `var result` shuttling.
15. `gateway/device/HiddenApps.kt`: `launch()` can resurrect target after concurrent `clear()`/`release()`, `launchVisible()` unconditionally drops concurrent `clearVersions`, `guarded()` reads `target(owner)` twice non-atomically and can pass stale `targetGeneration`, `release()` races with `ensureBound()` on `boundOwners` and `boundOwners` ignores `DisplayPolicy` changes, split non-atomic `targets` and `takenOver` maps, and unhandled `SupervisorJob`.
