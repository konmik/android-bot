# Task name
Redesign progress indicator

## Task description
Redesign progress indicators across the app. The current line at the top is ugly and not consistent with the design of rounded cards.

## Details
- In `androidApp/src/main/kotlin/com/zoffl/mybot/ui/components/LoadingLayer.kt`, both `ContentReloadProgress` (`testTag("content-reload-progress")`) and `LoadingLayer` (`testTag("loading-layer")`) currently render a full-width `LinearProgressIndicator` along the top edge.
- `ContentReloadProgress` is overlaid at the top of rounded `SettingsGroup` cards (`RoundedCornerShape(20.dp)` / `28.dp`) in `SettingsComponents.kt` (`SettingsCategory`) and `ProjectDetailsDialog.kt`, as well as in `ChatPromptComposer.kt`, `ChatScreen.kt`, `DefaultModelScreen.kt`, `ProviderEditorScreen.kt`, `ProvidersScreen.kt`, `ProviderSelectionScreen.kt`, `SearchScreen.kt`, `SearchCatalogueScreen.kt`, and `SearchEngineScreen.kt`.
- `LoadingLayer` is placed at `Alignment.TopCenter` across screens, dialogs, and overlays (`ChatScreen.kt`, `ChatImagePresentation.kt`, `MainScreen.kt`, `ProjectDetailsDialog.kt`, `NewProjectDialog.kt`, `AdbSetupScreen.kt`, `SettingsPage.kt`, `ProviderAuthScreen.kt`, `ProviderEditorScreen.kt`, `ProviderDialogs.kt`, `ProviderSelectionScreen.kt`, `SearchEngineScreen.kt`).
- Redesign the progress indicator(s) so they visually harmonize with the rounded-card UI across screens, dialogs, and card sections, and update `LoadingLayerTest` and any other affected UI tests.
