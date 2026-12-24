# Task name
Re-architecture each screen and ViewModel

## Task description
Run `re-architecture` for each screen+ViewModel separately and refactor it. Then adjust the Compose hierarchy to reflect the changes, then run `re-architecture` again until a consensus is found. Commit after each screen.

## Details
- Process each screen/dialog and ViewModel pair independently, finishing the full loop (`re-architecture` -> refactor -> adjust Compose hierarchy to match the refactored state shape -> re-run `re-architecture` until no further ownership or state-shape violations remain -> verify and commit) before moving to the next screen.
- Current screen/dialog + ViewModel pairs under `androidApp/src/main/kotlin/com/zoffl/mybot/ui/`:
  - `App.kt` + `AppViewModel.kt`
  - `main/MainScreen.kt` + `main/MainViewModel.kt`
  - `chat/ChatScreen.kt` + `chat/ChatViewModel.kt`
  - `projects/NewProjectDialog.kt` + `projects/NewProjectViewModel.kt`
  - `projectdetails/ProjectDetailsDialog.kt` + `projectdetails/ProjectDetailsViewModel.kt`
  - `settings/home/SettingsHomeScreen.kt` + `settings/home/SettingsHomeViewModel.kt`
  - `settings/adbsetup/AdbSetupScreen.kt` + `settings/adbsetup/AdbSetupViewModel.kt`
  - `settings/appinformation/AppInformationScreen.kt` + `settings/appinformation/AppInformationViewModel.kt`
  - `settings/backupconnection/BackupConnectionScreen.kt` + `settings/backupconnection/BackupConnectionViewModel.kt`
  - `settings/defaultmodel/DefaultModelScreen.kt` + `settings/defaultmodel/DefaultModelViewModel.kt`
  - `settings/devicecontrol/DeviceControlScreen.kt` + `settings/devicecontrol/DeviceControlViewModel.kt`
  - `settings/licenses/LicensesScreen.kt` + `settings/licenses/LicensesViewModel.kt`
  - `settings/providerauth/ProviderAuthScreen.kt` + `settings/providerauth/ProviderAuthViewModel.kt`
  - `settings/providereditor/ProviderEditorScreen.kt` + `settings/providereditor/ProviderEditorViewModel.kt`
  - `settings/providers/ProvidersScreen.kt` + `settings/providers/ProvidersViewModel.kt`
  - `settings/providerselection/ProviderSelectionScreen.kt` + `settings/providerselection/ProviderSelectionViewModel.kt`
  - `settings/screencredential/ScreenCredentialScreen.kt` + `settings/screencredential/ScreenCredentialViewModel.kt`
  - `settings/search/SearchScreen.kt` + `settings/search/SearchViewModel.kt`
  - `settings/searchcatalogue/SearchCatalogueScreen.kt` + `settings/searchcatalogue/SearchCatalogueViewModel.kt`
  - `settings/searchengine/SearchEngineScreen.kt` + `settings/searchengine/SearchEngineViewModel.kt`
- Include any supporting composables and helpers belonging to each screen's package when refactoring and adjusting the Compose hierarchy.
