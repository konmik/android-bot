# Task name
Remove loading logic in list of chats

## Task description
Remove loading logic in the list of chats. It must show instantaneously and must not preload anything, since it is just a list of folders and nothing takes long enough to show a progress indicator.

## Details
- In `androidApp/src/main/kotlin/com/zoffl/mybot/ui/main/MainScreen.kt`, the screen currently renders `LoadingLayer(state.loading, ...)` and only displays the chat/project folder list when `state is MainUiState.Ready`.
- In `androidApp/src/main/kotlin/com/zoffl/mybot/ui/main/MainViewModel.kt`, `MainUiState.Ready` is gated on `SetupReadiness` reaching `SetupReady`, and `loading` is driven by `Readiness.Loading` (across `provider`, `device`, `credential`, `search`) and `isCheckingConfiguredModel` (`catalog.refreshing && catalog.configuredDefaultModel() != null`).
- In `androidApp/src/main/kotlin/com/zoffl/mybot/ui/AppViewModel.kt` and `androidApp/src/main/kotlin/com/zoffl/mybot/stateful/projects/ProjectChats.kt`, `AppViewModel` asynchronously invokes `projects.initialize()`, which calls `ProjectStore.load()` (`storage.prepare()` + reading stored projects on `dispatchers.io`) and `ensureOpenChatSessionId()`, while `App.kt` also gates `Destination.Chat`, `Destination.NewProject`, and `Destination.ProjectDetails` on `SetupReady`.
- Remove the loading progress indicator and preloading/readiness-loading wait from the chat list so the list of chats/folders renders immediately without preloading, deferring heavy setup/runtime/provider work until needed, and update affected UI/unit tests accordingly.
