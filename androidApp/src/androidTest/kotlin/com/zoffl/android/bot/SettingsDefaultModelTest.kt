package com.zoffl.android.bot

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.test.espresso.Espresso.closeSoftKeyboard
import com.zoffl.android.bot.TestApp as App
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.chatPhaseOf
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SettingsDefaultModelTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun currentModelDoesNotInventAnEmptyDefault() {
        val model = AvailableModel("deepseek", "deepseek-v4-pro", "DeepSeek V4 Pro")
        val catalog = ProviderCatalog(models = listOf(model))
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready(ChatConversationData(cwd = "/workspace", model = modelRefOf(model))))),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("DeepSeek V4 Pro / deepseek").assertDoesNotExist()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("DeepSeek V4 Pro").assertDoesNotExist()
        compose.onNodeWithText("deepseek").assertDoesNotExist()
        compose.onNodeWithText("Default: No model selected").assertDoesNotExist()
        compose.openDefaultModel("No default model")
        compose.onNodeWithText("DeepSeek V4 Pro").assertIsNotSelected()
        compose.onNodeWithText("Default").assertDoesNotExist()
    }

    @Test
    fun modelSearchDoesNotSelectAnotherModelForPi() {
        val first = AvailableModel("openai", "first", "First model")
        val second = AvailableModel("openai", "second", "Second model")
        val catalog = ProviderCatalog(models = listOf(first, second), defaultModel = modelRefOf(first))
        var selections = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready(ChatConversationData(cwd = "/workspace", model = modelRefOf(first))))),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
                setDefaultModel = setDefaultModel@{
                    selections++
                    Result.Success(catalog.copy(defaultModel = it))
                },
                queryProviders = queryProviders@{ query -> Result.Success(catalog.copy(models = if (query.modelSearch == "second") listOf(second) else catalog.models)) },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.openDefaultModel("First model")
        compose.onNodeWithText("First model").assertIsSelected()
        compose.onNodeWithText("Only models from configured providers are shown.").assertIsDisplayed()
        compose.onNodeWithText("Only models that support images can be selected.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Search models").performTextReplacement("second")
        compose.onNodeWithText("Second model").assertIsNotSelected()
        compose.onNodeWithText("Select").assertDoesNotExist()
        compose.onNodeWithText("Set as default").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, selections) }
        closeSoftKeyboard()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.openDefaultModel("First model")
        compose.onNodeWithText("First model").assertIsSelected()
    }

    @Test
    fun defaultModelCanBeChosenFromConfiguredProviders() {
        val first = AvailableModel("openai", "first", "First model")
        val second = AvailableModel("anthropic", "second", "Second model")
        var catalog = ProviderCatalog(models = listOf(first, second), defaultModel = modelRefOf(first))
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
                setDefaultModel = setDefaultModel@{ ref ->
                    Result.Success(run {
                        catalog = catalog.copy(defaultModel = ref)
                        catalog
                    })
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("First model / openai").assertIsDisplayed()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("First model").performScrollTo().assertExists()
        compose.onNodeWithText("openai").assertIsDisplayed()
        compose.openDefaultModel("First model")
        compose.onNodeWithText("Second model").performClick()
        compose.onNodeWithText("Second model").assertIsSelected()
        compose.onNodeWithContentDescription("Search models").assertIsDisplayed()
        compose.onNodeWithText("Choose model").assertDoesNotExist()
        compose.onNodeWithText("Select").assertDoesNotExist()
        compose.onNodeWithText("Set as default").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Second model").assertIsDisplayed()
        compose.onNodeWithText("anthropic").assertIsDisplayed()
        compose.runOnIdle { assertEquals(modelRefOf(second), catalog.defaultModel) }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Second model / anthropic").assertIsDisplayed()
        compose.onNodeWithText("Connection").assertIsDisplayed()
    }

    @Test
    fun modelSearchKeepsSelectionAndHandlesNoMatches() {
        val first = AvailableModel("openai", "first-id", "First model")
        val second = AvailableModel("anthropic", "second-id", "Second model")
        var catalog = ProviderCatalog(models = listOf(first, second), defaultModel = modelRefOf(first))
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
                queryProviders = queryProviders@{ query ->
                    Result.Success(run {
                        catalog.copy(models = when (query.modelSearch.lowercase()) {
                            "anthropic", "second model" -> listOf(second)
                            "first-id" -> listOf(first)
                            "missing-model" -> emptyList()
                            else -> listOf(first, second)
                        })
                    })
                },
                setDefaultModel = setDefaultModel@{ ref ->
                    Result.Success(run {
                        catalog = catalog.copy(defaultModel = ref)
                        catalog
                    })
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.openDefaultModel("First model")
        compose.onNodeWithText("First model").assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
        compose.onNodeWithText("Second model").assertIsNotSelected()
        compose.onNodeWithContentDescription("Search models").performTextReplacement("ANTHROPIC")
        compose.onNodeWithText("First model").assertDoesNotExist()
        compose.onNodeWithText("Second model").assertIsDisplayed()
        compose.onNodeWithContentDescription("Search models").performTextReplacement("FIRST-ID")
        compose.onNodeWithText("First model").assertIsSelected()
        compose.onNodeWithText("Second model").assertDoesNotExist()
        compose.onNodeWithContentDescription("Search models").performTextReplacement("SeCoNd MoDeL")
        compose.onNodeWithText("Second model").assertIsDisplayed()
        closeSoftKeyboard()
        compose.onNodeWithContentDescription("Search models").assert(hasText("SeCoNd MoDeL"))
        compose.onNodeWithText("First model").assertDoesNotExist()
        compose.onNodeWithText("Second model").assertIsDisplayed().assertIsNotSelected()
        compose.onNodeWithContentDescription("Search models").performTextReplacement("missing-model")
        compose.onNodeWithText("No models found").assertIsDisplayed()
        compose.onNodeWithText("Second model").assertDoesNotExist()
        compose.onNodeWithContentDescription("Search models").performTextReplacement("")
        compose.onNodeWithText("No models found").assertDoesNotExist()
        compose.onNodeWithText("First model").assertIsSelected()
        closeSoftKeyboard()
        compose.onNodeWithText("Second model").performClick().assertIsSelected()
        compose.onNodeWithContentDescription("Search models").assertIsDisplayed()
        compose.runOnIdle { assertEquals(modelRefOf(second), catalog.defaultModel) }
    }

    @Test
    fun defaultModelWaitsForPiWhileBusyWithoutChangingTheConversation() {
        val first = AvailableModel("openai", "first", "First model")
        val second = AvailableModel("anthropic", "second", "Second model")
        val state = mutableStateOf<ChatState>(ChatState.Responding(ChatConversationData(model = modelRefOf(first), agentBusy = true, cwd = "/workspace")))
        var catalog = ProviderCatalog(models = listOf(first, second), defaultModel = modelRefOf(first))
        val selected = mutableListOf<ModelRef>()
        val response = CompletableDeferred<ProviderCatalog>()
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = state.value)),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
                setDefaultModel = setDefaultModel@{ ref ->
                    Result.Success(run {
                        selected.add(ref)
                        response.await().also { catalog = it }
                    })
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.openDefaultModel("First model")
        val backBefore = compose.onNodeWithContentDescription("Back").captureToImage().asAndroidBitmap()
        compose.onNodeWithText("Second model").performClick()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertDoesNotExist()
        compose.onNodeWithContentDescription("Search models").assertIsDisplayed().assertIsNotEnabled()
        Assert.assertTrue("Back must not blink while saving the default",
            backBefore.sameAs(compose.onNodeWithContentDescription("Back").captureToImage().asAndroidBitmap()))
        compose.onNodeWithText("First model").performTouchInput { click() }
        compose.onNodeWithText("First model").assertIsSelected().assertIsNotEnabled()
        compose.onNodeWithText("Second model").assertIsNotSelected().assertIsNotEnabled()
        compose.onNodeWithContentDescription("Back").assertIsEnabled()
        compose.runOnIdle {
            assertEquals(listOf(modelRefOf(second)), selected)
            assertEquals(modelRefOf(first), state.value.data.model)
            assertEquals(ChatPhase.Responding, chatPhaseOf(state.value))
            assertEquals(true, state.value.data.agentBusy)
            assertEquals(modelRefOf(first), catalog.defaultModel)
            response.complete(catalog.copy(defaultModel = modelRefOf(second)))
        }
        compose.onNodeWithText("Second model").assertIsSelected().assertIsEnabled()
        compose.onNodeWithText("First model").assertIsNotSelected().assertIsEnabled()
        compose.onNodeWithContentDescription("Search models").assertIsEnabled()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").assertIsEnabled().performClick()
        compose.onNodeWithText("Second model").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(modelRefOf(second)), selected)
            assertEquals(modelRefOf(second), catalog.defaultModel)
            assertEquals(modelRefOf(first), state.value.data.model)
        }
    }

    @Test
    fun anOpenConversationWithoutAModelCanSetADefaultWithoutSelectingForTheConversation() {
        val model = AvailableModel("openai", "first", "First model")
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(cwd = "/workspace")))
        var catalog = ProviderCatalog(models = listOf(model))
        val selections = mutableListOf<ModelRef>()
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = state.value)),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
                setDefaultModel = setDefaultModel@{ ref ->
                    Result.Success(run {
                        selections.add(ref)
                        catalog = catalog.copy(defaultModel = ref)
                        catalog
                    })
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.openDefaultModel("No default model")
        compose.onNodeWithText("First model").assertIsNotSelected().performClick()
        compose.onNodeWithText("First model").assertIsSelected()
        compose.onNodeWithContentDescription("Search models").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(modelRefOf(model)), selections)
            assertEquals(null, state.value.data.model)
            assertEquals(modelRefOf(model), catalog.defaultModel)
        }
    }

    @Test
    fun failedDefaultSelectionKeepsTheSavedModelAndCanBeRetried() {
        val first = AvailableModel("openai", "first", "First model")
        val second = AvailableModel("anthropic", "second", "Second model")
        var catalog = ProviderCatalog(models = listOf(first, second), defaultModel = modelRefOf(first))
        var selections = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
                setDefaultModel = setDefaultModel@{ ref ->
                    Result.Success(run {
                        if (++selections == 1) return@setDefaultModel Result.Failure("Pi could not save the default.")
                        catalog = catalog.copy(defaultModel = ref)
                        catalog
                    })
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.openDefaultModel("First model")
        compose.onNodeWithText("Second model").performClick()
        compose.onNodeWithText("Pi could not save the default.").assertIsDisplayed()
        compose.onNodeWithText("First model").assertIsSelected()
        compose.onNodeWithText("Second model").assertIsNotSelected().performClick()
        compose.onNodeWithText("Second model").assertIsSelected()
        compose.onNodeWithText("Pi could not save the default.").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(2, selections)
            assertEquals(modelRefOf(second), catalog.defaultModel)
        }
    }

    @Test
    fun openingDefaultModelsShowsCachedModelsAndRefreshesEachTime() {
        val first = AvailableModel("native", "first", "First model")
        val second = AvailableModel("native", "second", "Second model")
        val third = AvailableModel("native", "third", "Third model")
        var catalog = ProviderCatalog(models = listOf(first), defaultModel = modelRefOf(first))
        val refreshes = List(2) { CompletableDeferred<AvailableModel>() }
        var refreshCount = 0
        var selected = modelRefOf(first)
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
                refreshProviders = refreshProviders@{
                    val added = refreshes[refreshCount++].await()
                    catalog = catalog.copy(models = catalog.models + added, displayModels = catalog.displayModels + added)
                    Result.Success(catalog)
                },
                setDefaultModel = setDefaultModel@{ model ->
                    selected = model
                    catalog = catalog.copy(defaultModel = model)
                    Result.Success(catalog)
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.runOnIdle { assertEquals(0, refreshCount) }
        compose.openDefaultModel("First model")
        compose.onNodeWithText("First model").assertIsSelected()
        compose.onNodeWithText("Second model").assertDoesNotExist()
        compose.runOnIdle { refreshes[0].complete(second) }
        compose.onNodeWithText("Second model").assertIsEnabled().performClick().assertIsSelected()
        compose.runOnIdle { assertEquals(modelRefOf(second), selected) }
        compose.onNodeWithContentDescription("Back").assertIsEnabled().performClick()
        compose.onNodeWithText("Second model").assertIsDisplayed()
        compose.openDefaultModel("Second model")
        compose.onNodeWithText("Second model").assertIsSelected()
        compose.onNodeWithText("Third model").assertDoesNotExist()
        compose.runOnIdle { refreshes[1].complete(third) }
        compose.onNodeWithText("Third model").assertIsDisplayed()
    }

    @Test
    fun aWorkerFailureStopsRefreshWithoutDiscardingModels() {
        val model = AvailableModel("native", "model", "Native model")
        val catalog = mutableStateOf(ProviderCatalog(models = listOf(model)))
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready(ChatConversationData(cwd = "/workspace", model = modelRefOf(model))), providers = fixtureProvider(catalog.value))),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog.value) },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.openDefaultModel("No default model")
        compose.runOnIdle { catalog.value = catalog.value.copy(refreshing = true) }
        compose.onNodeWithText("Refreshing model catalogs...").assertDoesNotExist()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        compose.onNodeWithText("Native model").assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle {
            catalog.value = catalog.value.copy(refreshing = false, refreshError = "Native worker disconnected.")
        }
        compose.onNodeWithText("Refreshing model catalogs...").assertDoesNotExist()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertDoesNotExist()
        compose.onNodeWithText("Native model").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("Native worker disconnected.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Native worker disconnected.").assertDoesNotExist()
        compose.onNodeWithText("Add provider").assertIsDisplayed()
    }
}
