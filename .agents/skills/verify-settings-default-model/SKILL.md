---
name: verify-settings-default-model
description: Check that Settings displays Pi's default model after changes to the settings UI, model catalog, model selection, persistence, or provider client.
---

# Verify the model shown in Settings

Property: The model shown on Settings home and under Default model equals the default used by a fresh Pi conversation in the same workspace.

Harm: Users can see one model in Settings while new conversations use another.

Run from the repository root:

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .agents/skills/verify-settings-default-model/check.ps1
```

The command selects the repository's personal emulator with `/pick-emulator`, builds the instrumentation tests under the separate `com.zoffl.mybot.verification` app ID, and runs the real Compose UI with the bundled Pi runtime. It uses an isolated test application directory. It does not send prompts to a model. If dependency preparation requests it, run `./install.ps1` and repeat the command.

## Interpret the result

Read the instrumented test results under `androidApp/build/outputs/androidTest-results/connected/debug` when the command fails. A compilation, installation, startup, or timeout error is not evidence of a mismatch.

`settingsSummaryMatchesPiDefault` checks the summary under Providers and models on Settings home. `defaultModelSectionMatchesPiDefault` checks the Default model section on the providers page. Each checks six combinations: no user-selected default, Pro as the saved default, or Flash as the saved default, each with Pro or Flash selected only for the conversation. The models are `deepseek/deepseek-v4-pro` and `deepseek/deepseek-flash` from the bundled catalog.

`chatStartupSavesPiDefaultBeforeSettingsOpen` starts a real conversation before opening Settings and requires the saved default pair to match its model. The other checks open Settings first. Both startup orders must initialize Pi's global settings before returning a catalog or a ready conversation.

The providers page must show a single Default model section and no Current model section.

For an explicit default, the test saves it through `ProviderModelsClient`. For automatic initialization, it leaves default selection to the host startup. It closes and reopens the settings connection, checks the saved Pi settings, and opens a fresh Pi conversation. That fresh conversation's reported model is the independent expected value. It selects the conversation-only model in another real Pi conversation, opens Settings through the real app navigation, and compares visible text against the expected value. Neither Pi selection nor Settings rendering is copied into a model.

The test aggregates visible mismatches across the four combinations. Keep mismatches as findings. Do not change product code or weaken expectations just to make verification pass. To distinguish a product bug from a test error, compare the fresh conversation's model, the provider catalog's default, the saved settings, and the text named in the failure.

This is a finite runtime integration check, not an unbounded formal proof. It covers automatic initialization, workspace defaults with configured DeepSeek authentication, connection reopening, persistence, and a different conversation-only selection. It does not cover project overrides, missing authentication, catalog removal, authentication changes, arbitrary model names, process crashes, every asynchronous ordering, or external edits while Settings remains open.

## Confirm it detects a break

Run only the providers-page check first:

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .agents/skills/verify-settings-default-model/check.ps1 -Case defaultModelSectionMatchesPiDefault
```

With no concurrent edits to the providers screen, temporarily replace `catalog.defaultModel?.let { model ->` with `currentModel?.let { model ->` in `shared/src/commonMain/kotlin/com/zoffl/mybot/ui/settings/providers/ProvidersScreen.kt`. Preserve the exact original bytes before editing. Repeat the command. It must fail when the conversation's model differs from Pi's default. Restore the exact original bytes in a finally block. Repeat the command and require it to pass. Then run the full command and report any remaining findings.

The Settings home check must reject showing the current conversation's model when it differs from Pi's default. Saving Pro as default and choosing Flash for only the current conversation must leave Pro visible on Settings home.

## Keep coverage aligned

Sync commit: `76bad6e7d6029b808921517f418833e6870d7979`.

Read changes to these files against that commit, including uncommitted changes:

- `scripts/runtime/environment/host.mjs`: initialization before opening the shared host.
- `scripts/runtime/environment/models.mjs`: `initializeDefaultModel`, `defaultModel`, `setDefaultModel`, `catalog`, `settingsWorker`.
- `scripts/runtime/environment/worker.mjs`: initialization, snapshot model, and persisted selection.
- `shared/src/androidMain/kotlin/com/zoffl/mybot/settings/ProviderModelsClient.kt`: connection context, catalog responses, and default requests.
- `shared/src/commonMain/kotlin/com/zoffl/mybot/ui/App.kt`: Settings bindings.
- `shared/src/commonMain/kotlin/com/zoffl/mybot/ui/settings/SettingsScreen.kt`: home summary and provider updates.
- `shared/src/commonMain/kotlin/com/zoffl/mybot/ui/settings/providers/ProvidersScreen.kt`: Default model display.
- `androidApp/src/androidTest/kotlin/com/zoffl/mybot/SettingsDefaultModelVerificationTest.kt`: scenarios and runtime oracle.
- `scripts/install/environment.json` and `scripts/install/pi_selection.py`: pinned Pi version and native selection integration. Do not test build scripts.

Move the sync commit forward only after checking that the tests still exercise the current code and expected product behavior. Use `/maintain-formal-verification-skill` to reconcile unchecked changes.
