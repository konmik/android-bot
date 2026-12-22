package com.zoffl.mybot

import io.mockk.mockk
import io.mockk.coEvery
import io.mockk.every
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertTrue

import com.zoffl.mybot.util.Result

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performImeAction
import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.Espresso.closeSoftKeyboard
import com.zoffl.mybot.stateful.chat.ChatConversationData
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.chatPhaseOf
import com.zoffl.mybot.TestApp as App
import com.zoffl.mybot.gateway.settings.BackupConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import com.zoffl.mybot.gateway.settings.ProviderMethod
import com.zoffl.mybot.gateway.settings.ModelProvider
import org.junit.Assert
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.stateful.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.gateway.settings.AuthPrompt
import android.content.ClipboardManager
import androidx.test.filters.LargeTest
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.stateful.settings.BackupSettingsState
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zoffl.mybot.ui.settings.backupconnection.BackupConnectionViewModel
import androidx.compose.material3.MaterialTheme
import com.zoffl.mybot.ui.settings.backupconnection.BackupConnectionScreen
import com.zoffl.mybot.stateful.chat.data

class SettingsTest {
    @get:Rule
    val compose = createComposeRule()

    private fun method(id: String, name: String) = ProviderMethod(id, name, "", true)

    private fun provider(id: String, name: String, configured: Boolean, methods: List<ProviderMethod>) =
        ModelProvider(id, name, configured, methods, if (configured) "API key configured" else "Not configured")

    @Test
    fun incompletePiRepliesDoNotBecomeConfiguredOrEmptyState() {
        Assert.assertThrows(SerializationException::class.java) {
            assertNotNull(Json.decodeFromString<ModelProvider>("""{"id":"openai","name":"OpenAI","configured":true,"methods":[]}"""))
        }
        Assert.assertThrows(SerializationException::class.java) {
            assertNotNull(Json.decodeFromString<ProviderMethod>("""{"id":"api_key","name":"API key","status":"configured"}"""))
        }
        Assert.assertThrows(SerializationException::class.java) {
            assertNotNull(Json.decodeFromString<ProviderCatalog>("{}"))
        }
    }

    @Test
    fun unreadAndFailedSettingsDoNotClaimEmptyConfiguration() {
        val providers = CompletableDeferred<Result<ProviderCatalog, String>>()
        val backup = CompletableDeferred<Result<BackupConnection, String>>()
        var providerLoads = 0
        var failBackupRead = true
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadProviders = loadProviders@{ if (++providerLoads == 1) providers.await() else Result.Success(ProviderCatalog()) },
                loadBackup = loadBackup@{ if (failBackupRead) backup.await() else Result.Success(BackupConnection("saved.example.com", "22", "user", "password", "/backups")) },
            )
        }
        openSettings()
        compose.onNodeWithText("No configured providers").assertDoesNotExist()
        compose.onNodeWithText("Not configured").assertDoesNotExist()
        compose.onNodeWithText("No model selected").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, providerLoads)
            backup.complete(Result.Failure("Backup settings could not be read."))
        }
        compose.onNodeWithText("No configured providers").assertDoesNotExist()
        compose.onNodeWithText("Not configured").assertDoesNotExist()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Preparing provider settings...").assertIsDisplayed()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        compose.onNodeWithText("Add provider").assertDoesNotExist()
        compose.onNodeWithText("Choose model").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").assertIsEnabled()
        compose.runOnIdle { providers.complete(Result.Failure("Pi settings could not be read.")) }
        compose.onNodeWithText("Pi settings could not be read.").assertIsDisplayed()
        compose.onNodeWithText("Preparing provider settings...").assertDoesNotExist()
        compose.onNodeWithText("No configured providers").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("No configured providers").assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, providerLoads) }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Connection").performClick()
        compose.onNodeWithText("Could not load the backup settings.").assertIsDisplayed()
        compose.onNodeWithText("Backup host").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.runOnIdle { failBackupRead = false }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Connection").performClick()
        compose.onNodeWithText("Backup host").assertIsDisplayed()
        compose.onNodeWithText("saved.example.com").assertIsDisplayed()
    }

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
        openSettings()
        compose.onNodeWithText("DeepSeek V4 Pro / deepseek").assertDoesNotExist()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("DeepSeek V4 Pro").assertDoesNotExist()
        compose.onNodeWithText("deepseek").assertDoesNotExist()
        compose.onNodeWithText("Default: No model selected").assertDoesNotExist()
        openDefaultModel("No default model")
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
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        openDefaultModel("First model")
        compose.onNodeWithText("First model").assertIsSelected()
        compose.onNodeWithText("Only showing models from configured providers.").assertIsDisplayed()
        compose.onNodeWithText("Only models supporting images can be selected.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Search models").performTextReplacement("second")
        compose.onNodeWithText("Second model").assertIsNotSelected()
        compose.onNodeWithText("Select").assertDoesNotExist()
        compose.onNodeWithText("Set as default").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, selections) }
        closeSoftKeyboard()
        compose.onNodeWithContentDescription("Back").performClick()
        openDefaultModel("First model")
        compose.onNodeWithText("First model").assertIsSelected()
    }

    @Test
    fun noninteractiveProviderMethodDoesNotStartLogin() {
        val method = ProviderMethod("api_key", "AWS credentials", "env: AWS_PROFILE", false)
        val provider = ModelProvider("amazon-bedrock", "Amazon Bedrock", true, listOf(method), "env: AWS_PROFILE")
        var loginCalls = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(ProviderCatalog(providers = listOf(provider))) },
                loginProvider = loginProvider@{ _, _ ->
                    loginCalls++
                    Result.Failure("A noninteractive method cannot start login.")
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Amazon Bedrock").performClick()
        compose.onNodeWithText("Amazon Bedrock setup").assertIsDisplayed()
        compose.onNodeWithText("AWS credentials").assertIsDisplayed()
        compose.onNodeWithText("Starting sign-in...").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, loginCalls) }
        compose.onNodeWithText("Close").performClick()
    }

    private fun captureDialog(name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.waitForIdle(500, 5_000)
        val screenshot = instrumentation.uiAutomation.takeScreenshot()
        File(instrumentation.targetContext.cacheDir, name).outputStream().use {
            screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        screenshot.recycle()
    }

    private fun openSettings() {
        if (compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithContentDescription("Back").performClick()
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.waitForIdle()
    }

    private fun openBackupField(label: String): SemanticsNodeInteraction {
        compose.onNodeWithText(label).performScrollTo().performClick()
        return compose.onNode(hasSetTextAction())
    }

    private fun openDefaultModel(modelLabel: String) {
        compose.onNodeWithText(modelLabel).performScrollTo().performClick()
        compose.onNodeWithContentDescription("Search models").assertIsDisplayed()
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    private fun editBackupField(label: String, value: String) {
        val field = openBackupField(label)
        if (label == "Backup password") {
            field.assert(SemanticsMatcher.expectValue(SemanticsProperties.Password, Unit))
        }
        field.performTextReplacement(value)
        closeSoftKeyboard()
        compose.onNodeWithText("OK").performClick()
    }

    private fun assertBackupField(label: String, value: String) {
        val field = openBackupField(label)
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString(value)))
        if (label == "Backup password") {
            field.assert(SemanticsMatcher.expectValue(SemanticsProperties.Password, Unit))
        }
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog()))
            .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    fun returningFromConnectionKeepsTheHomeScrollPosition() {
        compose.setContent {
            Box(Modifier.height(500.dp)) {
                App(
                    components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                    onSend = {},
                    loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
                )
            }
        }
        openSettings()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Connection").performClick()
        compose.onNodeWithText("Backup host").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Back up now").assertIsDisplayed()
    }

    @Test
    fun settingsHomeReadsBackupOnceForItsEntry() {
        var loads = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadBackup = loadBackup@{
                    loads++
                    Result.Success(BackupConnection())
                },
            )
        }
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithContentDescription("Settings").performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(1_000)
            compose.runOnIdle { assertEquals(1, loads) }
            compose.onNodeWithContentDescription("Back").assertExists()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithText("Device control").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, loads) }
    }

    @Test
    fun providerScreensReuseTheCatalogueWhenResumed() {
        var loads = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadProviders = loadProviders@{
                    loads++
                    Result.Success(ProviderCatalog())
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        openSettings()
        compose.onNodeWithText("Device control").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Connection").performClick()
        compose.onNodeWithText("Backup host").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.runOnIdle { assertEquals(1, loads) }
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("No configured providers").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, loads) }
        openDefaultModel("No default model")
        compose.runOnIdle { assertEquals(1, loads) }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("No configured providers").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, loads) }
    }

    @Test
    fun pendingCatalogDoesNotBlockBackAndCanLoadOnReturn() {
        val result = CompletableDeferred<ProviderCatalog>()
        var loads = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadProviders = loadProviders@{
                    loads++
                    Result.Success(result.await())
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        try {
            openSettings()
            compose.onNodeWithText("Providers and models").performClick()
            compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").assertIsEnabled()
            pressBack()
            compose.onNodeWithText("Connection").assertIsDisplayed()
            compose.onNodeWithText("Loading settings...").assertDoesNotExist()
            compose.runOnIdle { assertEquals(1, loads) }
            compose.onNodeWithText("Providers and models").performClick()
            compose.runOnIdle {
                assertEquals(1, loads)
                result.complete(ProviderCatalog())
            }
            compose.onNodeWithText("No configured providers").assertIsDisplayed()
        } finally { result.cancel() }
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
        openSettings()
        compose.onNodeWithText("First model / openai").assertIsDisplayed()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("First model").performScrollTo().assertExists()
        compose.onNodeWithText("openai").assertIsDisplayed()
        openDefaultModel("First model")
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
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        openDefaultModel("First model")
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
        compose.onNodeWithText("No models found.").assertIsDisplayed()
        compose.onNodeWithText("Second model").assertDoesNotExist()
        compose.onNodeWithContentDescription("Search models").performTextReplacement("")
        compose.onNodeWithText("No models found.").assertDoesNotExist()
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
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        openDefaultModel("First model")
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
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        openDefaultModel("No default model")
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
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        openDefaultModel("First model")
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
    fun addProviderChoosesTheProviderBeforeChoosingItsMethod() {
        val catalog = ProviderCatalog(providers = listOf(
            provider("both", "Example provider", false, listOf(method("oauth", "Account"), method("api_key", "API key"))),
            provider("api", "Example API", false, listOf(method("api_key", "API key"))),
        ))
        val queries = mutableListOf<ProviderQuery>()
        val logins = mutableListOf<Pair<String, String>>()
        val answers = mutableListOf<String>()
        val auth = mutableStateOf<ProviderAuthState>(ProviderAuthState.Idle)
        val authenticated = CompletableDeferred<ProviderCatalog>()
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                providerAuth = auth.value,
                loadProviders = { Result.Success(catalog) },
                queryProviders = { query ->
                    queries.add(query)
                    Result.Success(catalog)
                },
                loginProvider = { provider, method ->
                    logins.add(provider to method)
                    auth.value = ProviderAuthState.Active(prompt = AuthPrompt("secret", "Enter your API key"))
                    Result.Success(authenticated.await())
                },
                respondToAuth = { answer ->
                    answers.add(answer)
                    if (answers.size == 1) {
                        auth.value = ProviderAuthState.Active(prompt = AuthPrompt("input", "Enter an endpoint"))
                    } else {
                        auth.value = ProviderAuthState.Idle
                        authenticated.complete(catalog)
                    }
                    Result.Success(Unit)
                },
                cancelAuth = { auth.value = ProviderAuthState.Idle },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").performClick()
        val radio = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
        val account = compose.onNode(hasText("Sign in with an account") and radio)
        val apiKey = compose.onNode(hasText("Sign in with an API key") and radio)
        val search = compose.onNodeWithContentDescription("Search providers")
        compose.onNode(isDialog()).assertDoesNotExist()
        account.assertDoesNotExist()
        apiKey.assertDoesNotExist()
        compose.onNodeWithText("Example provider").assertIsDisplayed()
        compose.onNodeWithText("Example API").assertIsDisplayed()

        search.performTextReplacement("Example")
        closeSoftKeyboard()
        compose.onNodeWithText("Example provider").performClick()
        search.assertDoesNotExist()
        account.assertIsSelected()
        apiKey.assertIsNotSelected()
        compose.runOnIdle { assertEquals(listOf("both" to "api_key"), logins) }
        compose.onNodeWithText("API key").assertDoesNotExist()
        apiKey.performClick().assertIsSelected()
        compose.onNodeWithTag("content-reload-progress").assertDoesNotExist()
        account.assertIsNotSelected()
        compose.onNodeWithText("Enter your API key").assertIsDisplayed()
        val keyField = compose.onNodeWithText("API key")
        keyField.assertIsDisplayed().assert(SemanticsMatcher.expectValue(SemanticsProperties.Password, Unit))
            .performTextInput("discarded-key")
        closeSoftKeyboard()
        account.performClick().assertIsSelected()
        keyField.assertDoesNotExist()
        apiKey.performClick().assertIsSelected()
        compose.onNodeWithTag("content-reload-progress").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("both" to "api_key"), logins) }
        keyField.performTextInput("test-key")
        closeSoftKeyboard()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("Connect").performClick()
        compose.onNodeWithText("Enter an endpoint").assertIsDisplayed()
        compose.onNodeWithText("Response").performTextInput("test-endpoint")
        closeSoftKeyboard()
        compose.onNodeWithText("Connect").performClick()
        compose.onNodeWithText("Connected").assertIsDisplayed()
        apiKey.assertIsSelected().assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(listOf(ProviderQuery(), ProviderQuery(providerSearch = "Example")), queries)
            assertEquals(List(2) { "both" to "api_key" }, logins)
            assertEquals(listOf("test-key", "test-endpoint"), answers)
        }
        pressBack()
        compose.onNodeWithText("Discard").performClick()
        search.assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("Example")))
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Add provider").assertIsDisplayed()
    }

    @Test
    fun configuredProviderWithOneMethodStartsLoginDirectly() {
        val auth = mutableStateOf<ProviderAuthState>(ProviderAuthState.Idle)
        val result = CompletableDeferred<ProviderCatalog>()
        val provider = provider("deepseek", "DeepSeek", true,
            listOf(method("api_key", "DeepSeek API key")))
        val catalog = ProviderCatalog(providers = listOf(provider))
        var requested: Pair<String, String>? = null
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                providerAuth = auth.value,
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
                loginProvider = loginProvider@{ id, method ->
                    Result.Success(run {
                        requested = id to method
                        auth.value = ProviderAuthState.Active(
                            prompt = AuthPrompt("secret", "Enter DeepSeek API key"))
                        result.await()
                    })
                },
                cancelAuth = {
                    auth.value = ProviderAuthState.Idle
                    result.cancel()
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("DeepSeek").performClick()
        compose.onNodeWithText("Select authentication method for DeepSeek:").assertDoesNotExist()
        compose.onNodeWithText("Enter DeepSeek API key").assertIsDisplayed()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle { assertEquals("deepseek" to "api_key", requested) }
        compose.onNodeWithContentDescription("Back").assertIsEnabled().performClick()
        compose.onNodeWithText("Enter DeepSeek API key").assertDoesNotExist()
        compose.onNodeWithText("Select authentication method for DeepSeek:").assertDoesNotExist()
        compose.onNodeWithText("DeepSeek").assertIsDisplayed()
        compose.onNodeWithText("Add provider").assertIsDisplayed()
    }

    @Test
    fun cancellingAuthenticationReturnsToTheConfiguredProviderMethodChoice() {
        val auth = mutableStateOf<ProviderAuthState>(ProviderAuthState.Idle)
        val result = CompletableDeferred<ProviderCatalog>()
        val provider = provider("openai", "OpenAI", true, listOf(
            method("oauth", "Sign in with ChatGPT"),
            method("api_key", "OpenAI API key"),
        ))
        val catalog = ProviderCatalog(providers = listOf(provider))
        var requested: Pair<String, String>? = null
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                providerAuth = auth.value,
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
                loginProvider = loginProvider@{ id, method ->
                    Result.Success(run {
                        requested = id to method
                        auth.value = ProviderAuthState.Active(
                            prompt = AuthPrompt("secret", "Enter OpenAI API key"))
                        result.await()
                    })
                },
                cancelAuth = {
                    auth.value = ProviderAuthState.Idle
                    result.cancel()
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("OpenAI").performClick()
        compose.onNodeWithText("Select authentication method for OpenAI:").assertIsDisplayed()
        compose.onNodeWithText("Sign in with ChatGPT").assertIsDisplayed()
        compose.onNodeWithText("OpenAI API key").assertIsDisplayed()
        compose.runOnIdle { assertEquals(null, requested) }
        compose.onNodeWithText("OpenAI API key").performClick()
        compose.onNodeWithText("Enter OpenAI API key").assertIsDisplayed()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle { assertEquals("openai" to "api_key", requested) }
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Enter OpenAI API key").assertDoesNotExist()
        compose.onNodeWithText("Select authentication method for OpenAI:").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("OpenAI").assertIsDisplayed()
    }

    @Test
    fun authenticationShowsStartingThenActionableDeviceInstructions() {
        val auth = mutableStateOf<ProviderAuthState>(ProviderAuthState.Idle)
        val result = CompletableDeferred<ProviderCatalog>()
        val catalog = ProviderCatalog(providers = listOf(
            provider("openai", "OpenAI", false,
                listOf(method("oauth", "Sign in with ChatGPT"))),
        ))
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                providerAuth = auth.value,
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
                loginProvider = loginProvider@{ _, _ ->
                    Result.Success(run {
                        auth.value = ProviderAuthState.Active()
                        result.await()
                    })
                },
                cancelAuth = {
                    auth.value = ProviderAuthState.Idle
                    result.cancel()
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("OpenAI").performClick()
        compose.onNodeWithText("Connect").performClick()
        compose.onNodeWithText("Sign in").assertIsDisplayed()
        compose.onNodeWithText("OpenAI").assertIsDisplayed()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithTag("loading-layer").assertIsDisplayed()
        compose.onNodeWithText("Waiting for authentication...").assertDoesNotExist()
        val url = "https://example.com/device"
        compose.runOnIdle {
            auth.value = ProviderAuthState.Active(
                eventType = "device_code", userCode = "ABCD-1234", url = url,
                message = "Approve the code on the provider website.")
        }
        compose.onNodeWithTag("loading-layer").assertDoesNotExist()
        compose.onAllNodes(hasText("ABCD-1234")).assertCountEquals(1)
        compose.onNodeWithText("Open browser").assertIsDisplayed()
        compose.onNodeWithText("Copy URL").assertIsDisplayed().performClick()
        compose.onNodeWithText("URL copied to clipboard").assertIsDisplayed()
        val clipboard = InstrumentationRegistry.getInstrumentation().targetContext
            .getSystemService(ClipboardManager::class.java)
        compose.runOnIdle {
            assertEquals(url, clipboard.primaryClip!!.getItemAt(0).text.toString())
            auth.value = (auth.value as ProviderAuthState.Active).copy(message = "Checking approval...")
        }
        compose.onNodeWithText("Checking approval...").assertIsDisplayed()
        compose.onAllNodes(hasText("ABCD-1234")).assertCountEquals(1)
        compose.onNodeWithText("Cancel").performClick()
    }

    @Test
    fun authenticationPromptAcceptsAnEmptyResponseFromTheKeyboard() {
        val auth = mutableStateOf<ProviderAuthState>(ProviderAuthState.Idle)
        val result = CompletableDeferred<ProviderCatalog>()
        val catalog = ProviderCatalog(providers = listOf(
            provider("github-copilot", "GitHub Copilot", false,
                listOf(method("oauth", "GitHub Copilot"))),
        ))
        var response: String? = null
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                providerAuth = auth.value,
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
                loginProvider = loginProvider@{ _, _ ->
                    Result.Success(run {
                        auth.value = ProviderAuthState.Active(
                            prompt = AuthPrompt("text",
                                "GitHub Enterprise URL/domain (blank for github.com)"))
                        result.await()
                    })
                },
                respondToAuth = respondToAuth@{ value ->
                    response = value
                    Result.Success(Unit)
                },
                cancelAuth = {
                    auth.value = ProviderAuthState.Idle
                    result.cancel()
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("GitHub Copilot").performClick()
        compose.onNodeWithText("Connect").performClick()
        compose.onNodeWithText("Sign in").assertIsDisplayed()
        compose.onNodeWithText("GitHub Copilot").assertIsDisplayed()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("Response").performClick().performImeAction()
        compose.runOnIdle { assertEquals("", response) }
        closeSoftKeyboard()
        compose.onNodeWithText("Cancel").performClick()
    }

    @Test
    fun providerLoginMasksSecretsAndCanBeCancelled() {
        val auth = mutableStateOf<ProviderAuthState>(ProviderAuthState.Idle)
        val result = CompletableDeferred<ProviderCatalog>()
        val catalog = ProviderCatalog(providers = listOf(
            provider("openai", "OpenAI", false, listOf(method("api_key", "OpenAI API key"))),
        ))
        var cancellations = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                providerAuth = auth.value,
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
                loginProvider = loginProvider@{ provider, method ->
                    Result.Success(run {
                        assertEquals("openai", provider)
                        assertEquals("api_key", method)
                        auth.value = ProviderAuthState.Active(
                            prompt = AuthPrompt("secret", "Enter your API key"))
                        result.await()
                    })
                },
                cancelAuth = {
                    cancellations++
                    auth.value = ProviderAuthState.Idle
                    result.cancel()
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").performScrollTo().performClick()
        compose.onNodeWithText("OpenAI").performClick()

        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("API key").assert(SemanticsMatcher.expectValue(SemanticsProperties.Password, Unit))
        compose.onNodeWithText("API key").performTextInput("private-provider-key")
        closeSoftKeyboard()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Discard").performClick()
        compose.onNodeWithText("Enter your API key").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, cancellations) }
        compose.onNodeWithContentDescription("Search providers").assertIsDisplayed()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Search providers").assertDoesNotExist()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("Add provider").assertIsDisplayed()
    }

    @Test
    @LargeTest
    fun longAuthenticationKeepsResponseAndActionsReachableWithKeyboard() {
        val auth = mutableStateOf<ProviderAuthState>(ProviderAuthState.Idle)
        val result = CompletableDeferred<ProviderCatalog>()
        val catalog = ProviderCatalog(providers = listOf(
            provider("openai", "OpenAI", false,
                listOf(method("oauth", "Browser login"))),
        ))
        var response: String? = null
        var cancellations = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                providerAuth = auth.value,
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
                loginProvider = loginProvider@{ _, _ ->
                    Result.Success(run {
                        auth.value = ProviderAuthState.Active(
                            message = "Complete authentication in your browser. ".repeat(30),
                            url = "https://example.com/authenticate?token=" + "a".repeat(250),
                            prompt = AuthPrompt("input", "Enter the code from your browser"))
                        result.await()
                    })
                },
                respondToAuth = respondToAuth@{ value ->
                    response = value
                    Result.Success(Unit)
                },
                cancelAuth = {
                    cancellations++
                    auth.value = ProviderAuthState.Idle
                    result.cancel()
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").performScrollTo().performClick()
        compose.onNodeWithText("OpenAI").performClick()
        compose.onNodeWithText("Connect").performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        captureDialog("settings-auth-method-dialog.png")

        compose.onNodeWithText("Response").performScrollTo().performClick().performTextInput("123456")
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val serviceInfo = automation.serviceInfo
        val flags = serviceInfo.flags
        try {
            serviceInfo.flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            automation.serviceInfo = serviceInfo
            compose.waitUntil(5_000) { automation.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
            captureDialog("settings-auth-dialog.png")
        } finally {
            serviceInfo.flags = flags
            automation.serviceInfo = serviceInfo
        }
        compose.onNodeWithText("Continue").assertIsDisplayed()
        compose.onNodeWithText("Continue").performClick()
        compose.runOnIdle { assertEquals("123456", response) }
        compose.onNodeWithText("Cancel").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, cancellations) }
    }

    @Test
    fun providerSearchHandlesNoMatchesAndFindsProviderById() {
        val catalog = ProviderCatalog(providers = listOf(
            provider("provider-id", "Example provider", false,
                listOf(method("api_key", "API key"))),
        ))
        compose.setContent { App(
            components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
            onSend = {},
            loadProviders = loadProviders@{ Result.Success(catalog) },
            queryProviders = queryProviders@{ query -> Result.Success(catalog.copy(providerMatches = if (query.providerSearch == "missing") emptyList() else listOf("provider-id"))) },
            loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
        ) }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").performScrollTo().performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithContentDescription("Search providers").performTextReplacement("missing")
        compose.onNodeWithText("No matching providers").assertIsDisplayed()
        compose.onNodeWithContentDescription("Search providers").performTextReplacement("PROVIDER-ID")
        compose.onNodeWithText("Example provider").assertIsDisplayed()
        compose.onNodeWithContentDescription("Search providers").assertIsDisplayed()
        closeSoftKeyboard()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Search providers").assertDoesNotExist()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("Add provider").assertIsDisplayed()
    }

    @Test
    fun savingAConnectedProviderUpdatesHome() {
        val model = AvailableModel("openai", "first", "First model")
        val provider = provider("openai", "OpenAI", false,
            listOf(method("api_key", "OpenAI API key")))
        var catalog = ProviderCatalog(providers = listOf(provider))
        val result = CompletableDeferred<ProviderCatalog>()
        val auth = mutableStateOf<ProviderAuthState>(ProviderAuthState.Idle)
        val answered = CompletableDeferred<Unit>()
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                providerAuth = auth.value,
                loadProviders = loadProviders@{ Result.Success(catalog) },
                loginProvider = loginProvider@{ _, _ ->
                    auth.value = ProviderAuthState.Active(prompt = AuthPrompt("secret", "Enter your API key"))
                    answered.await()
                    Result.Success(result.await().also { catalog = it })
                },
                respondToAuth = { _ ->
                    answered.complete(Unit)
                    auth.value = ProviderAuthState.Idle
                    Result.Success(Unit)
                },
                cancelAuth = { auth.value = ProviderAuthState.Idle },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        openSettings()
        compose.onNodeWithText("No configured providers").assertDoesNotExist()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("OpenAI").performClick()
        compose.onNodeWithText("API key").performTextInput("test-key")
        closeSoftKeyboard()
        compose.onNodeWithText("Connect").performScrollTo().performClick()

        compose.onNodeWithContentDescription("Back").assertIsEnabled()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("Connection").assertDoesNotExist()
        compose.runOnIdle {
            result.complete(catalog.copy(providers = listOf(provider.copy(configured = true, status = "API key configured")),
                models = listOf(model), displayModels = listOf(model), defaultModel = modelRefOf(model)))
        }
        compose.onNodeWithText("Connected").assertIsDisplayed()
        compose.onNodeWithText("Save").performClick()
        compose.onNode(hasText("OpenAI") and hasText("API key configured") and hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText("API key configured").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("First model / OpenAI").assertIsDisplayed()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNode(hasText("OpenAI") and hasText("API key configured") and hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText("API key configured").assertIsDisplayed()
    }

    @Test
    fun systemBackCancelsAuthenticationAndIgnoresLateCompletion() {
        val provider = provider("openai", "OpenAI", false,
            listOf(method("api_key", "OpenAI API key")))
        val catalog = ProviderCatalog(providers = listOf(provider))
        val result = CompletableDeferred<ProviderCatalog>()
        val auth = mutableStateOf<ProviderAuthState>(ProviderAuthState.Idle)
        val answered = CompletableDeferred<Unit>()
        var cancellations = 0
        var attempts = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                providerAuth = auth.value,
                loadProviders = loadProviders@{ Result.Success(catalog) },
                loginProvider = loginProvider@{ _, _ ->
                    attempts++
                    auth.value = ProviderAuthState.Active(prompt = AuthPrompt("secret", "Enter your API key"))
                    answered.await()
                    Result.Success(withContext(NonCancellable) { result.await() })
                },
                respondToAuth = { _ ->
                    answered.complete(Unit)
                    auth.value = ProviderAuthState.Idle
                    Result.Success(Unit)
                },
                cancelAuth = { cancellations++; auth.value = ProviderAuthState.Idle },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        try {
            openSettings()
            compose.onNodeWithText("Providers and models").performClick()
            compose.onNodeWithText("Add provider").performClick()
            compose.onNode(isDialog()).assertDoesNotExist()
            compose.onNodeWithText("OpenAI").performClick()
            compose.onNodeWithText("API key").performTextInput("test-key")
            closeSoftKeyboard()
            compose.onNodeWithText("Connect").performScrollTo().performClick()
            compose.runOnIdle { assertEquals(2, attempts); assertTrue(answered.isCompleted) }
            compose.onNodeWithContentDescription("Back").assertIsEnabled()
            pressBack()
            compose.onNodeWithText("Sign in").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(2, cancellations)
                result.complete(catalog.copy(providers = listOf(provider.copy(configured = true,
                    status = "API key configured"))))
            }
            compose.onNodeWithText("Connected").assertDoesNotExist()
            compose.onNode(isDialog()).assertDoesNotExist()
            compose.onNodeWithContentDescription("Search providers").assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithContentDescription("Search providers").assertDoesNotExist()
            compose.onNode(isDialog()).assertDoesNotExist()
            compose.onNodeWithText("No configured providers").assertIsDisplayed()
            compose.runOnIdle { assertEquals(2, cancellations) }
        } finally { result.cancel() }
    }

    @Test
    fun remountingConnectionDiscardsUnsavedEditsAndKeepsLoadedConnection() {
        val original = BackupConnection("saved.example.com", "22", "user", "password", "/backups")
        val settingsState = MutableStateFlow<BackupSettingsState>(BackupSettingsState.Unloaded)
        val store = mockk<BackupSettings> {
            every { state } returns settingsState
            coEvery { load() } answers {
                settingsState.value = BackupSettingsState.Loaded(original)
                Result.Success(original)
            }
            coEvery { save(any()) } returns Result.Success(Unit)
        }
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            val model = viewModel {
                BackupConnectionViewModel(store)
            }
            MaterialTheme {
                BackupConnectionScreen(
                    onBack = {}, model = model)
            }
        }
        openBackupField("Backup host").performTextReplacement("unfinished.example.com")
        restoration.emulateSavedInstanceStateRestore()
        assertBackupField("Backup host", original.host)
    }

    @Test
    fun cancelAndSystemBackDiscardBackupDrafts() {
        val original = BackupConnection("saved.example.com", "22", "user", "password", "/backups")
        var saves = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(original) },
                saveBackup = saveBackup@{
                    saves++
                    Result.Success(Unit)
                },
            )
        }
        openSettings()
        compose.onNodeWithText("Connection").performClick()
        editBackupField("Backup host", "cancelled.example.com")
        closeSoftKeyboard()
        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        compose.onNodeWithText("saved.example.com").assertIsDisplayed()
        compose.onNodeWithText("Connection").performClick()
        assertBackupField("Backup host", original.host)
        editBackupField("Backup host", "discarded.example.com")
        closeSoftKeyboard()
        pressBack()
        compose.onNodeWithText("Connections").assertIsDisplayed()
        compose.onNodeWithText("Connection").performClick()
        assertBackupField("Backup host", original.host)
        compose.runOnIdle { assertEquals(0, saves) }
    }

    @Test
    fun cancellingAFieldEditKeepsTheBackupDraft() {
        val original = BackupConnection("saved.example.com", "22", "user", "password", "/backups")
        var saved: BackupConnection? = null
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(original) },
                saveBackup = saveBackup@{
                    saved = it
                    Result.Success(Unit)
                },
            )
        }
        openSettings()
        compose.onNodeWithText("Connection").performClick()
        editBackupField("Backup host", "draft.example.com")
        openBackupField("Backup host").performTextReplacement("cancelled.example.com")
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        assertBackupField("Backup host", "draft.example.com")
        openBackupField("Backup username").performTextReplacement("discarded-user")
        closeSoftKeyboard()
        pressBack()
        assertBackupField("Backup username", original.username)
        compose.onNodeWithText("Save backup").performScrollTo().assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        compose.runOnIdle { assertEquals(original.copy(host = "draft.example.com"), saved) }
    }

    @Test
    fun backupIsSavedWithoutAnApiKeyAndLoadedAgain() {
        var saved = BackupConnection()
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(saved) },
                saveBackup = saveBackup@{
                    saved = it
                    Result.Success(Unit)
                },
            )
        }
        openSettings()
        compose.onNodeWithText("Connection").performClick()
        compose.onNodeWithText("FTP").assertDoesNotExist()
        compose.onNodeWithText("SFTP").assertDoesNotExist()
        assertBackupField("Backup port", "22")
        for ((label, value) in listOf("Backup host" to "backup.example.com", "Backup port" to "2022",
            "Backup username" to "test-user", "Backup password" to "test-password", "Backup folder" to "/backups")) {
            editBackupField(label, value)
        }
        compose.onNodeWithText("test-password", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Save backup").performScrollTo().performClick()
        compose.onNodeWithText("backup.example.com").assertExists()
        compose.runOnIdle {
            assertEquals(BackupConnection("backup.example.com", "2022", "test-user", "test-password", "/backups"), saved)
        }
        compose.onNodeWithText("Connection").performClick()
        assertBackupField("Backup host", "backup.example.com")
        assertBackupField("Backup password", "test-password")
        compose.onNodeWithText("test-password", substring = true).assertDoesNotExist()
    }

    @Test
    fun anUnwiredBackupSaverCannotReportSavedSettings() {
        val original = BackupConnection("saved.example.com", "22", "user", "password", "/backups")
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(original) },
            )
        }
        openSettings()
        compose.onNodeWithText("Connection").performClick()
        editBackupField("Backup host", "changed.example.com")
        closeSoftKeyboard()
        compose.onNodeWithText("Save backup").performScrollTo().performClick()
        compose.onNodeWithText("Could not save the backup settings. Try again.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Backup settings saved.").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("saved.example.com").assertIsDisplayed()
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
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.runOnIdle { assertEquals(0, refreshCount) }
        openDefaultModel("First model")
        compose.onNodeWithText("First model").assertIsSelected()
        compose.onNodeWithText("Second model").assertDoesNotExist()
        compose.runOnIdle { refreshes[0].complete(second) }
        compose.onNodeWithText("Second model").assertIsEnabled().performClick().assertIsSelected()
        compose.runOnIdle { assertEquals(modelRefOf(second), selected) }
        compose.onNodeWithContentDescription("Back").assertIsEnabled().performClick()
        compose.onNodeWithText("Second model").assertIsDisplayed()
        openDefaultModel("Second model")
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
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        openDefaultModel("No default model")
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

    @Test
    fun invalidBackupAndCancelledChangesDoNotOverwriteSavedConnection() {
        val original = BackupConnection("backup.example.com", "21", "test-user", "test-password", "/backups")
        var saves = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(original) },
                saveBackup = saveBackup@{
                    saves++
                    Result.Success(Unit)
                },
            )
        }
        openSettings()
        compose.onNodeWithText("Connection").performClick()
        for ((label, invalid, valid, error) in listOf(
            listOf("Backup host", "", original.host, "Enter a valid backup host."),
            listOf("Backup port", "65536", original.port, "Enter a backup port between 1 and 65535."),
            listOf("Backup username", "", original.username, "Enter a backup username."),
            listOf("Backup password", "", original.password, "Enter a backup password."),
            listOf("Backup folder", "relative", original.folder, "Enter an absolute backup folder starting with /."),
        )) {
            editBackupField(label, invalid)
            closeSoftKeyboard()
            compose.onNodeWithText("Save backup").performScrollTo().performClick()
            compose.onNodeWithText(error).performScrollTo().assertExists()
            compose.runOnIdle { assertEquals(0, saves) }
            editBackupField(label, valid)
        }
        editBackupField("Backup host", "discarded.example.com")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Connection").performClick()
        assertBackupField("Backup host", original.host)
        compose.runOnIdle { assertEquals(0, saves) }
    }

    @Test
    fun backupCompletesWhileChatStartsOrResponds() {
        val state = mutableStateOf<ChatState>(ChatState.Starting())
        var backups = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = state.value)),
                onSend = {},
                onBackup = onBackup@{
                    backups++
                    Result.Success(Unit)
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection("saved.example.com", "22", "user", "password", "/backups")) },
            )
        }
        openSettings()
        for ((index, nextState) in listOf(ChatState.Starting(), ChatState.Responding()).withIndex()) {
            compose.runOnIdle { state.value = nextState }
            compose.onNodeWithText("Back up now").performScrollTo().performClick()
            compose.onNodeWithText("Backup saved as backup-${index + 1}.zip.")
                .performScrollTo().assertExists()
            compose.runOnIdle { assertEquals(index + 1, backups) }
        }
    }

    @Test
    fun backupRunsWithoutSavingDraftsAndKeepsSettingsOpen() {
        var backups = 0
        var saves = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(BackupConnection("saved.example.com", "21", "user", "password", "/backups")) },
                saveBackup = saveBackup@{
                    saves++
                    Result.Success(Unit)
                },
                onBackup = onBackup@{
                    backups++
                    Result.Success(Unit)
                },
            )
        }
        openSettings()
        compose.onNodeWithText("Connection").performClick()
        editBackupField("Backup host", "")
        closeSoftKeyboard()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Back up now").performScrollTo().performClick()
        compose.onNodeWithText("Backup saved as backup-1.zip.").performScrollTo().assertExists()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsEnabled()
        compose.onNodeWithText("Connection").performClick()
        assertBackupField("Backup host", "saved.example.com")
        compose.runOnIdle {
            assertEquals(1, backups)
            assertEquals(0, saves)
        }
    }

    @Test
    fun failedBackupShowsASafeErrorAndCanBeRetried() {
        var backups = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                onBackup = onBackup@{
                    backups++
                    if (backups == 1) Result.Failure("secret-password") else Result.Success(Unit)
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection(host = "saved.example.com", username = "user", password = "fixture")) },
            )
        }
        openSettings()
        compose.onNodeWithText("Back up now").performScrollTo().performClick()
        compose.onNodeWithText("Could not complete the backup. Check the saved connection and try again.")
            .performScrollTo().assertExists()
        compose.onNodeWithText("secret-password", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithText("Backup saved as backup-2.zip.").performScrollTo().assertExists()
        compose.runOnIdle { assertEquals(2, backups) }
    }

    @Test
    fun missingBackupConnectionShowsSetupFeedbackAtTheAction() {
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState()),
                onSend = {},
                loadBackup = { Result.Success(BackupConnection()) },
            )
        }
        openSettings()
        compose.onNodeWithText("Back up now").performScrollTo().performClick()
        compose.onNodeWithText("Open Connection to set up backups.").assertIsDisplayed()
        compose.onNodeWithText("Back up now").assertIsEnabled()
    }

    @Test
    fun backupDisablesSettingsAndBackUntilItFinishes() {
        val result = CompletableDeferred<Unit>()
        var backups = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                onBackup = onBackup@{
                    backups++
                    result.await()
                    Result.Success(Unit)
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection("saved.example.com", "22", "user", "password", "/backups")) },
            )
        }
        openSettings()
        compose.onNodeWithText("Back up now").performScrollTo().performClick()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsNotEnabled()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        for (label in listOf("Providers and models", "Device control", "Connection")) {
            compose.onNode(hasText(label) and hasClickAction()).performScrollTo().assertIsNotEnabled()
        }
        compose.onNodeWithContentDescription("Back").assertIsNotEnabled()
        pressBack()
        compose.onNodeWithText("Back up now").assertIsNotEnabled()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, backups)
            result.complete(Unit)
        }
        compose.onNodeWithText("Backup saved as backup-1.zip.").performScrollTo().assertExists()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsEnabled()
        compose.onNodeWithContentDescription("Back").assertIsEnabled()
    }
}
