## Settings

### Settings follows AOSP design language.

- Use plain settings language without slogans.
- Match AOSP settings layouts, typography, and standard press ripples.
- Reuse components for cards, headers, rows, and actions.

Settings uses a navigation back stack with separate provider, default-model, authentication, device-control, backup-connection, and app-information screens. Shared settings components keep spacing and text styles consistent. Transitions follow [Navigation](navigation.md).

### Providers authenticate through Pi.

- Allow authentication with API keys and subscriptions supported by Pi.
- Provide an Add provider action on Providers and models.
- Use Pi's provider discovery, authentication, ordering, search, and model-selection logic.
- Skip the provider authentication-method selector when only one method is available.
- Close an authentication-method dialog immediately after selection.
- Show the authentication steps requested by Pi, including browser links, device codes, and secret entry.
- Display Pi's actual state instead of inventing provider, model, or authentication state in the app.

The settings worker drives Pi's model runtime and authentication callbacks. Android renders those prompts and sends replies to the worker. Credentials remain in Pi's private auth storage.

### The user can select Pi's default model.

- Show Pi's actual default model and provider.
- Allow searching available models and selecting a default.
- Persist the default through Pi instead of separate app preferences.
- Keep the current conversation's model separate from the default for new conversations.
- Avoid blinking or replacing the selection screen while saving a choice.

The model screen reads Pi's catalog and saved default. A row selection invokes Pi's default-model persistence; it does not switch the current conversation.

### Model effort uses Pi's choices without reloading the screen.

- Show the effort selector below the selected model.
- Use the selected model's supported effort levels from Pi's public API.
- Use Pi's effort normalization when a selected model does not support the current level.
- Keep effort capability and normalization logic outside the screen.
- Save effort without reloading the model list or showing a full-page loading overlay.
- Keep the effort field's appearance stable while saving.
- Preserve the search, scope, and list position when effort changes.

The settings worker uses Pi's `getSupportedThinkingLevels` and `clampThinkingLevel`. It stores effort through Pi's per-model settings. The ViewModel observes saved effort without invalidating model-list queries.

### Only models that support images can be selected.

- Exclude models without image input from selectable models.
- Apply the same restriction to initial model selection.
- Explain that only models supporting images can be selected.

The shared model runtime filters models using Pi's image-input capability. Both settings and conversation startup use that runtime.

### Model catalogs load without blocking unrelated settings.

- Load provider and model data only when needed.
- Avoid duplicate catalog loads.
- Use Pi's cached model lists and refresh them in the background.
- Reuse Pi's model snapshots across settings visits.
- Indicate when the model catalog is refreshing.

Settings home does not wait for a full catalog. Provider screens receive the current snapshot first, while the settings worker revalidates data and publishes updates. The default-model screen remains usable during a network refresh.

### Saved credentials stay outside Android backups.

- Exclude provider credentials and backup connection secrets from Android backup and device transfer.

Backup rules exclude Pi auth files and their temporary and backup files. Backup connection settings use private storage excluded from both mechanisms.

### Settings provides backup configuration, telemetry control, and Android debugging setup.

- Keep backup connection settings independent of provider authentication.
- Allow opening Android debugging setup.
- Provide a toggle in System settings to disable Firebase Analytics and Crashlytics collection.

The backup section is described in [Backup](backup.md). Analytics and crash reporting control is described in [Analytics](analytics.md). The Android debugging connection serves both visible and [hidden apps](hidden-launch.md). Device control settings also provide the always-on option described in [Virtual screen](virtual-screen.md).
