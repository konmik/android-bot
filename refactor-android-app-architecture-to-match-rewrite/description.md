# Task name
Refactor androidApp architecture to match rewrite

## Task description
Make and execute a detailed refactoring plan for androidApp to improve its architecture and align its components with rewrite and the Android architecture documents.

## Details

### Goal and boundaries
- Refactor `androidApp` so every layer and component follows `${env:SHARED_SKILLS}/android-architecture/spec/*` (`component-graph.md`, `stateful-components.md`, `state-and-concurrency.md`, `ui-example.md`) and `AGENTS.md`.
- Adopt `rewrite`'s core patterns and automated checks (`Stateful` helper, `AppDispatchers`, Koin-backed `AndroidComponentFactory`, strict one-way gateway boundaries, pure immutable data classes, ViewModel/Compose separation, `checkDataClasses`, `checkComponentArchitecture`).
- Keep `androidApp`'s architectural strengths where it already matches the spec better than `rewrite`: keep `AppVisibility` as a dedicated stateful component, and keep `SessionService` as a root in `service/` observing stateful components rather than living inside `gateway/` or decoding wire JSON.
- Do not copy `rewrite`'s violations: no collector-count callbacks between session registry and session, no state-publishing stores inside `gateway/`, no raw JSON decoding inside services, no unowned detached `CoroutineScope`s, and no eager `createdAtStart = true` background work outside roots.
- Preserve all existing `androidApp` features and specs under `spec/feature/androidApp/`. Refactor phase by phase, keeping builds and tests green after each phase.

### Phase 1: Core primitives, dispatchers, and dependency injection
1. Add `Stateful<T>`, `Transform<T>`, `Update<T>`, and `stateful(...)` in `androidApp` matching `rewrite`'s `util/Stateful.kt`. Register `statefulType` for `:androidApp` in `android-tooling.json` and remove unused `util/Update.kt`.
2. Replace `IoDispatcher` and `CoroutineModule` with `AppDispatchers` providing both `io` and `main` dispatchers (matching `rewrite`'s `util/AppDispatchers.kt`). Remove all hardcoded `Dispatchers.IO`, `Dispatchers.Main`, and `Dispatchers.Main.immediate` usages in `MyBotApplication`, `ProjectStore`, `AdbDiscovery`, `SessionService`, `AdbPairingService`, and `ScheduleService`.
3. Refactor `AndroidComponentFactory` to resolve `MainActivity`, services, broadcast receivers, and content providers through Koin registrations instead of calling constructors manually or passing lambda suppliers (`AdbInputProvider`).
4. Remove `createdAtStart = true` from `deviceRuntimeModule` (`DeviceRuntime`); trigger device runtime startup from an app or service root instead of DI initialization side effects.
5. Centralize hardcoded `delay(...)` and `withTimeout(...)` values into shared configuration constants instead of scattering magic durations across gateways, services, and stateful components.

### Phase 2: Pure immutable state types and atomic updates
1. Remove all methods, custom getters, body properties, secondary constructors, and `override` properties from Kotlin `data class` types so they contain only primary-constructor immutable data fields (moving derived logic to top-level pure functions):
   - Gateways: `ScreenshotGeometry`, `BackupConnection`, `AvailableModel`.
   - Stateful models: `ChatMessage`, `ConversationState`, `Project`, `ProjectsState`, `SessionLocalState`, `RegistryLocalState`, `AdbPairing` stages, `PermissionRequest` (`AppPermissions`), `ScheduledTaskDescription`, `TaskRunDescription`, `SearchConfiguration`, `SearchSettings`, `ProviderControlState`.
   - UI and navigation models: `ChatViewModelState`, `DraftRecovery`, `NewProjectUiState`, `ProviderEditorUiState`, `ProviderEditorEditState`, `SearchCatalogueViewModel` load stages, `SearchEngineUiState`, `SearchEngineEditState`, `NavigationMotion`, `SettingsDestination`.
2. Remove all non-data and runtime objects stored inside `MutableStateFlow` state:
   - Remove `ConversationSession` from `SessionLocalState` (`ScheduledTurn`).
   - Remove `List<ProjectSession>` and non-data reservation classes (`BackupReservation`, `ProjectChangeReservation`) from `RegistryLocalState`.
   - Remove `SupervisorJob`, `CoroutineScope`, and `Mutex` (`Lease.Held`) from `AndroidDeviceControl`'s `Control` state.
   - Remove `CompletableDeferred` (`CatalogLoad.Loading`) from `ProviderModelsClient`'s state.
3. Replace flat phase enums and nullable loading/error flags with `sealed interface` lifecycle stages (`Loading`, `Ready`, `Unavailable`/`Failed`, etc.) across stateful components and screen UI states.
4. Replace every direct `MutableStateFlow.value = ...` write across `androidApp` with pure atomic `update`, `getAndUpdate`, `updateAndGet`, or `stateful(...)`. Remove locks wrapped around state updates.

### Phase 3: One-way gateway boundaries and typed serialization
1. Remove all upward dependencies from `gateway/` to `stateful/` and `service/`:
   - `LinuxProcesses`: remove `DeviceSocketServer` and `AndroidDeviceControl` dependencies; accept mount path and display policy values as method arguments.
   - `AgentHostGateway`: remove `AndroidDeviceControl` dependency; keep device lease ownership and release in the stateful layer.
   - `PiSessionGateway`, `SessionEvent`, `SessionProtocol`, `gateway/projects/ProjectStore`, `ChatAttachmentStore`, `ChatImages`, `BackupArchive`, `SearchEngineCatalogue`, `AndroidKeyguard`, `DeviceAdbBackend`, `HiddenApps`, `HiddenCapture`, `HiddenDisplayController`, `HiddenInputController`, `ScreenUnlock`, `ScheduleAlarms`: own gateway-level data types inside `gateway/` and remove imports from `stateful.*` and `service.*`.
   - Move multi-component coordinators `ProjectBackup` and `ScreenUnlockService` out of `gateway/` into the stateful/service layer.
2. Ensure no gateway publishes application state:
   - Split `BackupSettings` into a pure file IO gateway (no `StateFlow`) and a stateful component in `stateful/`, replacing `ioDispatcher.limitedParallelism(1)` used as a lock across suspension.
3. Replace raw JSON tree manipulation (`JsonObject`, `JsonArray`, `JsonElement`, `JsonPrimitive`, `buildJsonObject`, `JsonTransformingSerializer`, `JsonFields.kt`) with `@Serializable` data classes encapsulated privately inside gateways:
   - Cover `AgentHostGateway`, `SessionEvent`, `SessionProtocol`, `ProviderProtocol`, `DeviceProtocol`, `DeviceActions`, `DeviceAdbBackend`, `AdbReply`, `HiddenApps`, `HiddenReplies`, `UserNotifications`, `DeviceCommandRouter`, `DeviceSocketServer`, `ProjectCommands`, `AdbConnection`, `DeviceControl`, `ScheduleTasks`, and `ChatTimelineState`.
   - Use only the shared `appJson` instance across the module.

### Phase 4: Runtime installer, host process runner, and Pi gateway stack
1. Refactor `AgentInstaller` and `AgentStorage` using `rewrite`'s `PiRuntimeInstaller` as reference:
   - Run all blocking archive, file, and file-lock IO on injected `AppDispatchers.io` with `runInterruptible`.
   - Remove the callback parameter in `AgentStorage.prepare(action)` and stop exposing raw `File` directory properties publicly.
   - Clean up staging directories in `try`/`finally` while preserving the original failure.
   - Make timezone refresh suspend on `AppDispatchers.io`.
2. Refactor `LinuxProcesses` and `AndroidProcessGroups` using `rewrite`'s `PiHostProcess` as reference while keeping POSIX process-group cleanup (`SIGTERM`/`SIGKILL` on the process group):
   - Keep OS process handles private inside the gateway instead of exposing `LinuxProcessId`.
   - Replace `@Synchronized` and `io.async { ... }.await()` with suspend functions on `AppDispatchers.io`, `runInterruptible`, a single writer lock for stdin ordering, and `try`/`finally` with `NonCancellable` cleanup.
3. Refactor `AgentHostGateway` and `PiSessionGateway` using `rewrite`'s `PiCommandClient` and `PiGateway` as reference:
   - Eliminate all `CompletableDeferred`, `WeakHashMap`, and `synchronized(lock)` blocks; coordinate with `StateFlow`, `SharedFlow`, `Channel`, and suspend functions.
   - Keep worker IDs, session IDs, retention tokens, and request IDs private inside the gateway; stop returning `AgentWorkerId` or `requestId` to stateful callers.
   - Subscribe to hot reply streams via `onSubscription` before sending requests, match replies by request ID and expected type, and unblock pending waits when the host closes or fails.
   - Keep close and cleanup work that must survive caller cancellation in the gateway's owner scope.
   - Expose clean gateway domain events via `Flow` and suspend command methods returning `Result`.

### Phase 5: Stateful components and registries
1. Projects (`StoredProjectRepository`, `ProjectManager`, `CreateProject`):
   - Remove blocking IO from constructor and property initializers (`store.load()` and lazy disk reads); start in `Loading` and initialize asynchronously on `AppDispatchers.io`.
   - Remove the redundant `CreateProject` single-method wrapper and collapse overlapping orchestration across `StoredProjectRepository`, `ProjectManager`, `ProjectChats`, and `ProjectSessionRegistry`.
   - Use `stateful(...)` with a sealed `ProjectsState`, pure mapping, and zero extra mutable fields or locks around state updates.
2. Chat session and session registry (`ConversationSession`, `ProjectSession`, `ProjectChats`, `ProjectSessionRegistry`):
   - Consolidate overlapping chat state so each piece of state has one owner, built on `stateful(...)` with sealed stages, one `MutableStateFlow`, zero extra mutable variables or maps, and no `awaitPublished()` workarounds.
   - Replace `requestControl` plus `awaitControl` plus `controlResults` maps with single `suspend fun` methods returning `Result`.
   - Keep `ProjectSessionRegistry` focused strictly on context-indexed session lookup and lifecycle (matching `component-graph.md`), moving backup coordination and project-deletion locking into dedicated coordination boundaries.
   - Do not use callbacks between the registry and sessions; coordinate lifecycle without constructor callbacks.
3. Device control, providers, credentials, web search, schedules, permissions, and readiness:
   - `AndroidDeviceControl`, `AdbConnection`, `AdbSetup`, `AdbPairing`, `HiddenDisplayPool`, `HiddenTarget`, `AdbInputSession`: remove all `CompletableDeferred`, `synchronized`, `Job`-returning methods (`finish`/`unregister` -> `suspend fun`), callbacks (`HiddenDisplayPool` lambdas, `AdbInputLeases.apply`), and upward imports to `service.device.AdbInputMethod`.
   - `ProviderModelsClient`, `ProviderWorker`, `ProviderCatalogRepository`, `ProviderCatalogCommands`: remove `CompletableDeferred`, `synchronized`, extra `var` fields, and `awaitPublished()`.
   - `ScreenCredentials`: remove `useCredential` callback lambda and separate keystore/file IO into a pure gateway.
   - `StoredWebSearch`: split settings file IO into a pure gateway and use `stateful(...)` with atomic updates.
   - `ScheduleTasks`: remove constructor blocking IO, `@Synchronized`, raw `JsonObject` parsing, and extra mutable maps alongside `mutableState`; move task file persistence into a pure gateway.
   - `AppPermissions`: move `AppOpsManager` listener registration into a gateway exposing a `Flow` and update state atomically.
   - `SetupReadiness`: remove imperative `canProceed()` bypass and rely on observed `state`.
   - Keep `AppVisibility` as a dedicated single-responsibility stateful component.

### Phase 6: Services
1. Refactor `SessionService`:
   - Keep `SessionService` as a root in `service/` observing stateful components through `combine` without wire JSON parsing.
   - Remove the unused `SessionServiceState` `StateFlow` (services are roots and publish no state).
   - Remove `runBlocking` from `onDestroy()` and replace hardcoded `Dispatchers.Main.immediate` and `5.minutes` with injected `AppDispatchers` and configured timeout constants.
   - Extract notification visibility and inactivity grace-period logic into a dedicated stateful tracker in `stateful/` (inspired by `rewrite`'s `PiProcessNotificationTracker`, using pure `combine`/state transitions) so `SessionService` only collects notification state, removes imperative `deviceControl.state.value` reads, and avoids side effects inside `onEach`.
2. Refactor `ScheduleService`, `ScheduleReceiver`, `AdbPairingService`, `HiddenAppServer`, `DeviceSocketServer`, `AdbInputMethod`, and `AdbInputProvider`:
   - Inject `AppDispatchers` everywhere and remove hardcoded `Dispatchers.Main`.
   - Remove `runBlocking` in `HiddenAppServer`.
   - Keep all launched coroutines inside owned scopes.

### Phase 7: ViewModels, navigation, and Compose UI
1. Remove ViewModel callbacks and imperative state bypasses:
   - Remove `AdbSetupActions` callback binding between `MainActivity` and `AdbSetupViewModel`; use pure gateways or direct UI/Activity event triggers.
   - Remove `onBack` and `onConnect` callback arguments and `CompletableDeferred` prompt waiters from `ProviderAuthViewModel`, `ProviderEditorViewModel`, and `SearchEngineViewModel`; expose `suspend fun` methods returning `Result`.
   - Remove `SideEffect` back-stack mutation and imperative `model.canOpenChat()` bypass in `App.kt` and `AppViewModel`.
2. Refactor ViewModels to follow `stateful(...)` and `ui-example.md`:
   - `ChatViewModel`: replace the multi-collector imperative model with `stateful(...)` combining dependencies through one pure function into a view-shaped sealed `ChatUiState`; expose `suspend fun` commands returning `Result` without reading own state when arguments can be passed; remove `Mutex` and `DictationSession` callback/multi-var wrapper (move `SpeechRecognizer` behind a pure gateway exposing a `Flow`).
   - `NewProjectViewModel` and `NewProjectDialog`: move text inputs, `saving`, and validation errors to Compose UI (matching `rewrite`'s `ProjectsScreen` and `ProjectsViewModel`), expose `suspend fun create(name, folder): Result<String, String>`, and remove `private var job: Job?`, `createdProjectFolder` navigation state, and `LifecycleResumeEffect`.
   - `MainViewModel` and all settings ViewModels (`DefaultModelViewModel`, `ProvidersViewModel`, `ProviderEditorViewModel`, `ProviderAuthViewModel`, `ProviderSelectionViewModel`, `BackupConnectionViewModel`, `ScreenCredentialViewModel`, `SearchViewModel`, `SearchCatalogueViewModel`, `SearchEngineViewModel`, `AppInformationViewModel`, `SettingsHomeViewModel`, `DeviceControlViewModel`): migrate to `stateful(...)` or single pure `combine` mapping, remove extra mutable `var`/`Job`/`CompletableDeferred` fields, remove direct `.value =` writes, and use suspend commands returning `Result`.
3. Align Compose screens with `ui-example.md`:
   - Keep text boxes, dialog visibility, button busy/enabled state (`rememberCoroutineScope` + `try`/`finally`), focus, and scroll layout in Compose.
   - Replace all `collectAsState()` calls with `collectAsStateWithLifecycle()`.
   - Remove unnecessary Compose effects (`SideEffect`, `LaunchedEffect`, `DisposableEffect`, `LifecycleResumeEffect`) that mirror business state or drive navigation, keeping only layout/presentation behavior that genuinely belongs in Compose.
   - Overlay loading progress above content with `AnimatedVisibility` instead of replacing screen content.

### Phase 8: Automated checks and verification
1. Enable `checkDataClasses` (`android-tooling/checks/check_data_classes.py`) and `checkComponentArchitecture` (`scripts/checks/check_component_architecture.py`, generalized to support `:androidApp` paths) in `:androidApp`'s Gradle verification tasks alongside all `android-tooling/gradle/source-checks.gradle` checks.
2. Update and expand unit and instrumented tests (using MockK mocks and virtual time via injected `AppDispatchers`) to cover every refactored gateway, stateful component, service, and ViewModel.
3. Run full verification:
   - `.\gradlew.bat :androidApp:testDebugUnitTest`
   - `.\gradlew.bat :androidApp:connectedDebugAndroidTest`
   - `node --test "tests/runtime/*.test.mjs"`
   - `.\gradlew.bat verify`
   - Run `verify-host-session-ownership` after host gateway and session ownership changes.
