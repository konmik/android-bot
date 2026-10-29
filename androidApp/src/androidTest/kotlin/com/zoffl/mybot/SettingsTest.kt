package com.zoffl.mybot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performImeAction
import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.Espresso.closeSoftKeyboard
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.TestApp as App
import com.zoffl.mybot.ui.AppState
import com.zoffl.mybot.settings.BackupConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

class SettingsTest {
    @get:Rule
    val compose = createComposeRule()

    private fun method(id: String, name: String) = com.zoffl.mybot.settings.ProviderMethod(id, name, "", true)

    private fun provider(id: String, name: String, configured: Boolean, methods: List<com.zoffl.mybot.settings.ProviderMethod>) =
        com.zoffl.mybot.settings.ModelProvider(id, name, configured, methods, if (configured) "API key configured" else "Not configured")

    @Test
    fun incompletePiRepliesDoNotBecomeConfiguredOrEmptyState() {
        org.junit.Assert.assertThrows(SerializationException::class.java) {
            Json.decodeFromString<com.zoffl.mybot.settings.ModelProvider>("""{"id":"openai","name":"OpenAI","configured":true,"methods":[]}""")
        }
        org.junit.Assert.assertThrows(SerializationException::class.java) {
            Json.decodeFromString<com.zoffl.mybot.settings.ProviderMethod>("""{"id":"api_key","name":"API key","status":"configured"}""")
        }
        org.junit.Assert.assertThrows(SerializationException::class.java) {
            Json.decodeFromString<com.zoffl.mybot.settings.ProviderCatalog>("{}")
        }
    }

    @Test
    fun unreadAndFailedSettingsDoNotClaimEmptyConfiguration() {
        val providers = CompletableDeferred<com.zoffl.mybot.settings.ProviderCatalog>()
        val backup = CompletableDeferred<BackupConnection>()
        var providerLoads = 0
        var failBackupRead = true
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadProviders = { if (++providerLoads <= 2) providers.await() else com.zoffl.mybot.settings.ProviderCatalog() },
                loadBackup = { if (failBackupRead) backup.await() else BackupConnection("saved.example.com", "22", "user", "password", "/backups") },
            )
        }
        openSettings()
        compose.onNodeWithText("No configured providers").assertDoesNotExist()
        compose.onNodeWithText("Not configured").assertDoesNotExist()
        compose.onNodeWithText("No model selected").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, providerLoads)
            backup.completeExceptionally(IllegalStateException("Backup settings could not be read."))
        }
        compose.onNodeWithText("No configured providers").assertDoesNotExist()
        compose.onNodeWithText("Not configured").assertDoesNotExist()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").assertDoesNotExist()
        compose.onNodeWithText("Choose model").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").assertIsEnabled()
        compose.runOnIdle { providers.completeExceptionally(IllegalStateException("Pi settings could not be read.")) }
        compose.onNodeWithText("Pi settings could not be read.").assertIsDisplayed()
        compose.onNodeWithText("Retry").performClick()
        compose.onNodeWithText("No configured providers").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Connection").performClick()
        compose.onNodeWithText("Could not load the backup settings.").assertIsDisplayed()
        compose.onNodeWithText("Backup host").assertDoesNotExist()
        compose.runOnIdle { failBackupRead = false }
        compose.onNodeWithText("Retry").performClick()
        compose.onNodeWithText("Backup host").assertIsDisplayed()
        compose.onNodeWithText("saved.example.com").assertIsDisplayed()
    }

    @Test
    fun currentModelDoesNotInventAnEmptyDefault() {
        val model = com.zoffl.mybot.settings.AvailableModel("deepseek", "deepseek-v4-pro", "DeepSeek V4 Pro")
        val catalog = com.zoffl.mybot.settings.ProviderCatalog(models = listOf(model))
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready, sessionId = "conversation", model = model.ref))),
                onSend = {},
                loadProviders = { catalog },
                loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
            )
        }
        openSettings()
        compose.onNodeWithText("DeepSeek V4 Pro / deepseek").assertDoesNotExist()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("DeepSeek V4 Pro").assertDoesNotExist()
        compose.onNodeWithText("deepseek").assertDoesNotExist()
        compose.onNodeWithText("Default: No model selected").assertDoesNotExist()
        openDefaultModel()
        compose.onNodeWithText("DeepSeek V4 Pro").assertIsNotSelected()
        compose.onNodeWithText("Default").assertDoesNotExist()
    }

    @Test
    fun modelSearchDoesNotSelectAnotherModelForPi() {
        val first = com.zoffl.mybot.settings.AvailableModel("openai", "first", "First model")
        val second = com.zoffl.mybot.settings.AvailableModel("openai", "second", "Second model")
        val catalog = com.zoffl.mybot.settings.ProviderCatalog(models = listOf(first, second), defaultModel = first.ref)
        var selections = 0
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready, sessionId = "conversation", model = first.ref))),
                onSend = {},
                loadProviders = { catalog },
                setDefaultModel = { selections++; catalog.copy(defaultModel = it) },
                queryProviders = { query -> catalog.copy(models = if (query.modelSearch == "second") listOf(second) else catalog.models) },
                loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        openDefaultModel()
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
        openDefaultModel()
        compose.onNodeWithText("First model").assertIsSelected()
    }

    @Test
    fun noninteractiveProviderMethodDoesNotStartLogin() {
        val method = com.zoffl.mybot.settings.ProviderMethod("api_key", "AWS credentials", "env: AWS_PROFILE", false)
        val provider = com.zoffl.mybot.settings.ModelProvider("amazon-bedrock", "Amazon Bedrock", true, listOf(method), "env: AWS_PROFILE")
        var loginCalls = 0
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadProviders = { com.zoffl.mybot.settings.ProviderCatalog(providers = listOf(provider)) },
                loginProvider = { _, _ -> loginCalls++; error("A noninteractive method cannot start login.") },
                loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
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

    private fun openDefaultModel() {
        compose.onNode(hasText("Default model") and hasClickAction()).performScrollTo().performClick()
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
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    fun returningFromConnectionKeepsTheHomeScrollPosition() {
        compose.setContent {
            Box(Modifier.height(500.dp)) {
                App(
                    appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                    onSend = {},
                    loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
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
    fun settingsHomeLoadsBackupWhenItsEntryResumes() {
        var loads = 0
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadBackup = { loads++; com.zoffl.mybot.settings.BackupConnection() },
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
    }

    @Test
    fun providerScreensLoadIndependentlyAndReloadWhenResumed() {
        var loads = 0
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadProviders = { loads++; com.zoffl.mybot.settings.ProviderCatalog() },
                loadBackup = { BackupConnection() },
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
        compose.runOnIdle { assertEquals(2, loads) }
        openDefaultModel()
        compose.runOnIdle { assertEquals(2, loads) }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("No configured providers").assertIsDisplayed()
        compose.runOnIdle { assertEquals(4, loads) }
    }

    @Test
    fun pendingCatalogDoesNotBlockBackAndCanLoadOnReturn() {
        val result = CompletableDeferred<com.zoffl.mybot.settings.ProviderCatalog>()
        var loads = 0
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadProviders = { loads++; result.await() },
                loadBackup = { BackupConnection() },
            )
        }
        try {
            openSettings()
            compose.onNodeWithText("Providers and models").performClick()
            compose.onNodeWithText("Loading settings...").assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").assertIsEnabled()
            pressBack()
            compose.onNodeWithText("Connection").assertIsDisplayed()
            compose.onNodeWithText("Loading settings...").assertDoesNotExist()
            compose.runOnIdle { assertEquals(2, loads) }
            compose.onNodeWithText("Providers and models").performClick()
            compose.runOnIdle {
                assertEquals(3, loads)
                result.complete(com.zoffl.mybot.settings.ProviderCatalog())
            }
            compose.onNodeWithText("No configured providers").assertIsDisplayed()
        } finally { result.cancel() }
    }

    @Test
    fun defaultModelCanBeChosenFromConfiguredProviders() {
        val first = com.zoffl.mybot.settings.AvailableModel("openai", "first", "First model")
        val second = com.zoffl.mybot.settings.AvailableModel("anthropic", "second", "Second model")
        var catalog = com.zoffl.mybot.settings.ProviderCatalog(models = listOf(first, second), defaultModel = first.ref)
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadProviders = { catalog },
                setDefaultModel = { ref ->
                catalog = catalog.copy(defaultModel = ref)
                catalog
            },
                loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
            )
        }
        openSettings()
        compose.onNodeWithText("First model / openai").assertIsDisplayed()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("First model").performScrollTo().assertExists()
        compose.onNodeWithText("openai").assertIsDisplayed()
        openDefaultModel()
        compose.onNodeWithText("Second model").performClick()
        compose.onNodeWithText("Second model").assertIsSelected()
        compose.onNodeWithContentDescription("Search models").assertIsDisplayed()
        compose.onNodeWithText("Choose model").assertDoesNotExist()
        compose.onNodeWithText("Select").assertDoesNotExist()
        compose.onNodeWithText("Set as default").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Second model").assertIsDisplayed()
        compose.onNodeWithText("anthropic").assertIsDisplayed()
        compose.runOnIdle { assertEquals(second.ref, catalog.defaultModel) }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Second model / anthropic").assertIsDisplayed()
        compose.onNodeWithText("Connection").assertIsDisplayed()
    }

    @Test
    fun modelSearchKeepsSelectionAndHandlesNoMatches() {
        val first = com.zoffl.mybot.settings.AvailableModel("openai", "first-id", "First model")
        val second = com.zoffl.mybot.settings.AvailableModel("anthropic", "second-id", "Second model")
        var catalog = com.zoffl.mybot.settings.ProviderCatalog(models = listOf(first, second), defaultModel = first.ref)
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadProviders = { catalog },
                queryProviders = { query ->
                catalog.copy(models = when (query.modelSearch.lowercase()) {
                    "anthropic", "second model" -> listOf(second)
                    "first-id" -> listOf(first)
                    "missing-model" -> emptyList()
                    else -> listOf(first, second)
                })
            },
                setDefaultModel = { ref ->
                catalog = catalog.copy(defaultModel = ref)
                catalog
            },
                loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        openDefaultModel()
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
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithContentDescription("Search models").assert(hasText("SeCoNd MoDeL"))
        compose.onNodeWithText("First model").assertDoesNotExist()
        compose.onNodeWithText("Second model").assertIsDisplayed()
        compose.onNodeWithContentDescription("Search models").performTextReplacement("missing-model")
        compose.onNodeWithText("No models found.").assertIsDisplayed()
        compose.onNodeWithText("Second model").assertDoesNotExist()
        compose.onNodeWithContentDescription("Search models").performTextReplacement("")
        compose.onNodeWithText("No models found.").assertDoesNotExist()
        compose.onNodeWithText("First model").assertIsSelected()
        closeSoftKeyboard()
        compose.onNodeWithText("Second model").performClick().assertIsSelected()
        compose.onNodeWithContentDescription("Search models").assertIsDisplayed()
        compose.runOnIdle { assertEquals(second.ref, catalog.defaultModel) }
    }

    @Test
    fun defaultModelWaitsForPiWhileBusyWithoutChangingTheConversation() {
        val first = com.zoffl.mybot.settings.AvailableModel("openai", "first", "First model")
        val second = com.zoffl.mybot.settings.AvailableModel("anthropic", "second", "Second model")
        val state = mutableStateOf(ChatState(model = first.ref, phase = ChatPhase.Responding, agentBusy = true, sessionId = "conversation"))
        var catalog = com.zoffl.mybot.settings.ProviderCatalog(models = listOf(first, second), defaultModel = first.ref)
        val selected = mutableListOf<com.zoffl.mybot.settings.ModelRef>()
        val response = CompletableDeferred<com.zoffl.mybot.settings.ProviderCatalog>()
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = state.value)),
                onSend = {},
                loadProviders = { catalog },
                setDefaultModel = { ref ->
                selected.add(ref)
                response.await().also { catalog = it }
            },
                loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        openDefaultModel()
        val backBefore = compose.onNodeWithContentDescription("Back").captureToImage().asAndroidBitmap()
        val addProviderBefore = compose.onNodeWithText("Add provider").captureToImage().asAndroidBitmap()
        compose.onNodeWithText("Second model").performClick()
        compose.onNodeWithContentDescription("Search models").assertIsEnabled()
        org.junit.Assert.assertTrue("Back must not blink while saving the default",
            backBefore.sameAs(compose.onNodeWithContentDescription("Back").captureToImage().asAndroidBitmap()))
        org.junit.Assert.assertTrue("Add provider must not blink while saving the default",
            addProviderBefore.sameAs(compose.onNodeWithText("Add provider").captureToImage().asAndroidBitmap()))
        compose.onNodeWithText("Add provider").assertIsEnabled()
        compose.onNodeWithText("First model").assertIsSelected().assertIsEnabled()
        compose.onNodeWithText("Second model").assertIsNotSelected().assertIsEnabled()
        compose.onNodeWithContentDescription("Back").assertIsEnabled()
        compose.runOnIdle {
            assertEquals(listOf(second.ref), selected)
            assertEquals(first.ref, state.value.model)
            assertEquals(ChatPhase.Responding, state.value.phase)
            assertEquals(true, state.value.agentBusy)
            assertEquals(first.ref, catalog.defaultModel)
            response.complete(catalog.copy(defaultModel = second.ref))
        }
        compose.onNodeWithText("Second model").assertIsSelected().assertIsEnabled()
        compose.onNodeWithText("First model").assertIsNotSelected()
        compose.onNodeWithContentDescription("Back").assertIsEnabled().performClick()
        compose.onNodeWithText("Second model").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(second.ref), selected)
            assertEquals(second.ref, catalog.defaultModel)
            assertEquals(first.ref, state.value.model)
        }
    }

    @Test
    fun anOpenConversationWithoutAModelCanSetADefaultWithoutSelectingForTheConversation() {
        val model = com.zoffl.mybot.settings.AvailableModel("openai", "first", "First model")
        val state = mutableStateOf(ChatState(phase = ChatPhase.Ready, sessionId = "conversation"))
        var catalog = com.zoffl.mybot.settings.ProviderCatalog(models = listOf(model))
        val selections = mutableListOf<com.zoffl.mybot.settings.ModelRef>()
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = state.value)),
                onSend = {},
                loadProviders = { catalog },
                setDefaultModel = { ref ->
                    selections.add(ref)
                    catalog = catalog.copy(defaultModel = ref)
                    catalog
                },
                loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        openDefaultModel()
        compose.onNodeWithText("First model").assertIsNotSelected().performClick()
        compose.onNodeWithText("First model").assertIsSelected()
        compose.onNodeWithContentDescription("Search models").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(model.ref), selections)
            assertEquals(null, state.value.model)
            assertEquals(model.ref, catalog.defaultModel)
        }
    }

    @Test
    fun failedDefaultSelectionKeepsTheSavedModelAndCanBeRetried() {
        val first = com.zoffl.mybot.settings.AvailableModel("openai", "first", "First model")
        val second = com.zoffl.mybot.settings.AvailableModel("anthropic", "second", "Second model")
        var catalog = com.zoffl.mybot.settings.ProviderCatalog(models = listOf(first, second), defaultModel = first.ref)
        var selections = 0
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadProviders = { catalog },
                setDefaultModel = { ref ->
                if (++selections == 1) error("Pi could not save the default.")
                catalog = catalog.copy(defaultModel = ref)
                catalog
            },
                loadBackup = { BackupConnection() },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        openDefaultModel()
        compose.onNodeWithText("Second model").performClick()
        compose.onNodeWithText("Pi could not save the default.").assertIsDisplayed()
        compose.onNodeWithText("First model").assertIsSelected()
        compose.onNodeWithText("Second model").assertIsNotSelected().performClick()
        compose.onNodeWithText("Second model").assertIsSelected()
        compose.onNodeWithText("Pi could not save the default.").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(2, selections)
            assertEquals(second.ref, catalog.defaultModel)
        }
    }

    @Test
    fun addingAProviderFromTheDefaultPickerReturnsToTheDefaultPicker() {
        val catalog = com.zoffl.mybot.settings.ProviderCatalog(providers = listOf(
            provider("deepseek", "DeepSeek", false, listOf(method("api_key", "DeepSeek API key")))))
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadProviders = { catalog },
                loadBackup = { BackupConnection() },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        openDefaultModel()
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("Select authentication method:").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithContentDescription("Search models").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("No configured providers").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Connection").assertIsDisplayed()
    }

    @Test
    fun choosingAnAuthenticationMethodKeepsItInTheBackPath() {
        val catalog = com.zoffl.mybot.settings.ProviderCatalog(providers = listOf(
            provider("openai", "OpenAI", false, listOf(
                method("oauth", "Sign in with ChatGPT"), method("api_key", "OpenAI API key")))))
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadProviders = { catalog },
                loadBackup = { BackupConnection() },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        for ((index, label) in listOf("Sign in with an account", "Sign in with an API key").withIndex()) {
            compose.onNodeWithText("Add provider").performClick()
            compose.onNodeWithText("Select authentication method:").assertIsDisplayed()
            compose.onNodeWithText(label).performClick()
            compose.onNodeWithText("Select authentication method:").assertDoesNotExist()
            compose.onNode(isDialog()).assertDoesNotExist()
            compose.onNodeWithContentDescription("Search providers").assertIsDisplayed()
            if (index == 0) compose.onNodeWithContentDescription("Back").performClick() else pressBack()
            compose.onNodeWithText("Select authentication method:").assertIsDisplayed()
            compose.onNodeWithContentDescription("Search providers").assertDoesNotExist()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNode(isDialog()).assertDoesNotExist()
            compose.onNodeWithText("Add provider").assertIsDisplayed()
        }
    }

    @Test
    fun configuredProviderWithOneMethodStartsLoginDirectly() {
        val auth = mutableStateOf(com.zoffl.mybot.settings.ProviderAuthState())
        val result = CompletableDeferred<com.zoffl.mybot.settings.ProviderCatalog>()
        val provider = provider("deepseek", "DeepSeek", true,
            listOf(method("api_key", "DeepSeek API key")))
        val catalog = com.zoffl.mybot.settings.ProviderCatalog(providers = listOf(provider))
        var requested: Pair<String, String>? = null
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                providerAuth = auth.value,
                onSend = {},
                loadProviders = { catalog },
                loginProvider = { id, method ->
                    requested = id to method
                    auth.value = com.zoffl.mybot.settings.ProviderAuthState(running = true,
                        prompt = com.zoffl.mybot.settings.AuthPrompt("key", "secret", "Enter DeepSeek API key"))
                    result.await()
                },
                cancelAuth = {
                    auth.value = com.zoffl.mybot.settings.ProviderAuthState()
                    result.cancel()
                },
                loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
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
        val auth = mutableStateOf(com.zoffl.mybot.settings.ProviderAuthState())
        val result = CompletableDeferred<com.zoffl.mybot.settings.ProviderCatalog>()
        val provider = provider("openai", "OpenAI", true, listOf(
            method("oauth", "Sign in with ChatGPT"),
            method("api_key", "OpenAI API key"),
        ))
        val catalog = com.zoffl.mybot.settings.ProviderCatalog(providers = listOf(provider))
        var requested: Pair<String, String>? = null
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                providerAuth = auth.value,
                onSend = {},
                loadProviders = { catalog },
                loginProvider = { id, method ->
                    requested = id to method
                    auth.value = com.zoffl.mybot.settings.ProviderAuthState(running = true,
                        prompt = com.zoffl.mybot.settings.AuthPrompt("key", "secret", "Enter OpenAI API key"))
                    result.await()
                },
                cancelAuth = {
                    auth.value = com.zoffl.mybot.settings.ProviderAuthState()
                    result.cancel()
                },
                loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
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
        val auth = mutableStateOf(com.zoffl.mybot.settings.ProviderAuthState())
        val result = CompletableDeferred<com.zoffl.mybot.settings.ProviderCatalog>()
        val catalog = com.zoffl.mybot.settings.ProviderCatalog(providers = listOf(
            provider("openai", "OpenAI", false,
                listOf(method("oauth", "Sign in with ChatGPT"))),
        ))
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                providerAuth = auth.value,
                onSend = {},
                loadProviders = { catalog },
                loginProvider = { _, _ ->
                    auth.value = com.zoffl.mybot.settings.ProviderAuthState(running = true)
                    result.await()
                },
                cancelAuth = {
                    auth.value = com.zoffl.mybot.settings.ProviderAuthState()
                    result.cancel()
                },
                loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("Sign in with an account").performClick()
        compose.onNodeWithText("OpenAI").performClick()
        compose.onNodeWithText("Login to OpenAI").assertIsDisplayed()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("Starting sign-in...").assertIsDisplayed()
        compose.onNodeWithText("Waiting for authentication...").assertDoesNotExist()
        val url = "https://example.com/device"
        compose.runOnIdle {
            auth.value = com.zoffl.mybot.settings.ProviderAuthState(running = true,
                eventType = "device_code", userCode = "ABCD-1234", url = url,
                message = "Approve the code on the provider website.")
        }
        compose.onNodeWithText("Starting sign-in...").assertDoesNotExist()
        compose.onAllNodes(hasText("ABCD-1234")).assertCountEquals(1)
        compose.onNodeWithText("Open browser").assertIsDisplayed()
        compose.onNodeWithText("Copy URL").assertIsDisplayed().performClick()
        compose.onNodeWithText("URL copied to clipboard").assertIsDisplayed()
        val clipboard = InstrumentationRegistry.getInstrumentation().targetContext
            .getSystemService(android.content.ClipboardManager::class.java)
        compose.runOnIdle {
            assertEquals(url, clipboard.primaryClip!!.getItemAt(0).text.toString())
            auth.value = auth.value.copy(message = "Checking approval...")
        }
        compose.onNodeWithText("Checking approval...").assertIsDisplayed()
        compose.onAllNodes(hasText("ABCD-1234")).assertCountEquals(1)
        compose.onNodeWithText("Cancel").performClick()
    }

    @Test
    fun authenticationPromptAcceptsAnEmptyResponseFromTheKeyboard() {
        val auth = mutableStateOf(com.zoffl.mybot.settings.ProviderAuthState())
        val result = CompletableDeferred<com.zoffl.mybot.settings.ProviderCatalog>()
        val catalog = com.zoffl.mybot.settings.ProviderCatalog(providers = listOf(
            provider("github-copilot", "GitHub Copilot", false,
                listOf(method("oauth", "GitHub Copilot"))),
        ))
        var response: Pair<String, String>? = null
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                providerAuth = auth.value,
                onSend = {},
                loadProviders = { catalog },
                loginProvider = { _, _ ->
                    auth.value = com.zoffl.mybot.settings.ProviderAuthState(running = true,
                        prompt = com.zoffl.mybot.settings.AuthPrompt("enterprise", "text",
                            "GitHub Enterprise URL/domain (blank for github.com)"))
                    result.await()
                },
                respondToAuth = { id, value -> response = id to value },
                cancelAuth = {
                    auth.value = com.zoffl.mybot.settings.ProviderAuthState()
                    result.cancel()
                },
                loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("Sign in with an account").performClick()
        compose.onNodeWithText("GitHub Copilot").performClick()
        compose.onNodeWithText("Login to GitHub Copilot").assertIsDisplayed()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("Response").performClick().performImeAction()
        compose.runOnIdle { assertEquals("enterprise" to "", response) }
        closeSoftKeyboard()
        compose.onNodeWithText("Cancel").performClick()
    }

    @Test
    fun providerLoginMasksSecretsAndCanBeCancelled() {
        val auth = mutableStateOf(com.zoffl.mybot.settings.ProviderAuthState())
        val result = CompletableDeferred<com.zoffl.mybot.settings.ProviderCatalog>()
        val catalog = com.zoffl.mybot.settings.ProviderCatalog(providers = listOf(
            provider("openai", "OpenAI", false, listOf(method("api_key", "OpenAI API key"))),
        ))
        var cancellations = 0
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                providerAuth = auth.value,
                onSend = {},
                loadProviders = { catalog },
                loginProvider = { provider, method ->
                    assertEquals("openai", provider)
                    assertEquals("api_key", method)
                    auth.value = com.zoffl.mybot.settings.ProviderAuthState(running = true,
                        prompt = com.zoffl.mybot.settings.AuthPrompt("prompt", "secret", "Enter your API key"))
                    result.await()
                },
                cancelAuth = {
                    cancellations++
                    auth.value = com.zoffl.mybot.settings.ProviderAuthState()
                    result.cancel()
                },
                loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").performScrollTo().performClick()
        compose.onNodeWithText("Sign in with an API key").performClick()
        compose.onNodeWithText("OpenAI").performClick()

        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("Response").assert(SemanticsMatcher.expectValue(SemanticsProperties.Password, Unit))
        compose.onNodeWithText("Response").performTextInput("private-provider-key")
        closeSoftKeyboard()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Enter your API key").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, cancellations) }
        compose.onNodeWithContentDescription("Search providers").assertIsDisplayed()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Select authentication method:").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("Add provider").assertIsDisplayed()
    }

    @Test
    @androidx.test.filters.LargeTest
    fun longAuthenticationKeepsResponseAndActionsReachableWithKeyboard() {
        val auth = mutableStateOf(com.zoffl.mybot.settings.ProviderAuthState())
        val result = CompletableDeferred<com.zoffl.mybot.settings.ProviderCatalog>()
        val catalog = com.zoffl.mybot.settings.ProviderCatalog(providers = listOf(
            provider("openai", "OpenAI", false,
                listOf(method("oauth", "Browser login"))),
        ))
        var response: Pair<String, String>? = null
        var cancellations = 0
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                providerAuth = auth.value,
                onSend = {},
                loadProviders = { catalog },
                loginProvider = { _, _ ->
                    auth.value = com.zoffl.mybot.settings.ProviderAuthState(running = true,
                        message = "Complete authentication in your browser. ".repeat(30),
                        url = "https://example.com/authenticate?token=" + "a".repeat(250),
                        prompt = com.zoffl.mybot.settings.AuthPrompt("browser-code", "input", "Enter the code from your browser"))
                    result.await()
                },
                respondToAuth = { id, value -> response = id to value },
                cancelAuth = {
                    cancellations++
                    auth.value = com.zoffl.mybot.settings.ProviderAuthState()
                    result.cancel()
                },
                loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").performScrollTo().performClick()
        compose.onNodeWithText("Sign in with an account").performClick()
        compose.onNodeWithText("OpenAI").performClick()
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
        compose.runOnIdle { assertEquals("browser-code" to "123456", response) }
        compose.onNodeWithText("Cancel").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, cancellations) }
    }

    @Test
    fun providerSearchHandlesNoMatchesAndFindsProviderById() {
        val catalog = com.zoffl.mybot.settings.ProviderCatalog(providers = listOf(
            provider("provider-id", "Example provider", false,
                listOf(method("api_key", "API key"))),
        ))
        compose.setContent { App(
            appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
            onSend = {},
            loadProviders = { catalog },
            queryProviders = { query -> catalog.copy(providerMatches = if (query.providerSearch == "missing") emptyList() else listOf("provider-id")) },
            loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
        ) }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").performScrollTo().performClick()
        compose.onNodeWithText("Sign in with an API key").performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithContentDescription("Search providers").performTextReplacement("missing")
        compose.onNodeWithText("No matching providers").assertIsDisplayed()
        compose.onNodeWithContentDescription("Search providers").performTextReplacement("PROVIDER-ID")
        compose.onNodeWithText("Example provider").assertIsDisplayed()
        compose.onNodeWithContentDescription("Search providers").assertIsDisplayed()
        closeSoftKeyboard()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Select authentication method:").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("Add provider").assertIsDisplayed()
    }

    @Test
    fun providerLoginUpdatesHomeAfterAuthentication() {
        val model = com.zoffl.mybot.settings.AvailableModel("openai", "first", "First model")
        val provider = provider("openai", "OpenAI", false,
            listOf(method("api_key", "OpenAI API key")))
        var catalog = com.zoffl.mybot.settings.ProviderCatalog(providers = listOf(provider))
        val result = CompletableDeferred<com.zoffl.mybot.settings.ProviderCatalog>()
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadProviders = { catalog },
                loginProvider = { _, _ -> result.await().also { catalog = it } },
                loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
            )
        }
        openSettings()
        compose.onNodeWithText("No configured providers").assertDoesNotExist()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("Sign in with an API key").performClick()
        compose.onNodeWithText("OpenAI").performClick()

        compose.onNodeWithContentDescription("Back").assertIsEnabled()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("Connection").assertDoesNotExist()
        compose.runOnIdle {
            result.complete(catalog.copy(providers = listOf(provider.copy(configured = true, status = "API key configured")),
                models = listOf(model), displayModels = listOf(model), defaultModel = model.ref))
        }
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
        val catalog = com.zoffl.mybot.settings.ProviderCatalog(providers = listOf(provider))
        val result = CompletableDeferred<com.zoffl.mybot.settings.ProviderCatalog>()
        var cancellations = 0
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadProviders = { catalog },
                loginProvider = { _, _ -> withContext(NonCancellable) { result.await() } },
                cancelAuth = { cancellations++ },
                loadBackup = { BackupConnection() },
            )
        }
        try {
            openSettings()
            compose.onNodeWithText("Providers and models").performClick()
            compose.onNodeWithText("Add provider").performClick()
            compose.onNodeWithText("Sign in with an API key").performClick()
            compose.onNode(isDialog()).assertDoesNotExist()
            compose.onNodeWithText("OpenAI").performClick()
            compose.onNodeWithText("Login to OpenAI").assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").assertIsEnabled()
            pressBack()
            compose.onNodeWithContentDescription("Search providers").assertIsDisplayed()
            compose.onNodeWithText("Login to OpenAI").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(1, cancellations)
                result.complete(catalog.copy(providers = listOf(provider.copy(configured = true,
                    status = "API key configured"))))
            }
            compose.onNodeWithContentDescription("Search providers").assertIsDisplayed()
            compose.onNode(isDialog()).assertDoesNotExist()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithText("Select authentication method:").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNode(isDialog()).assertDoesNotExist()
            compose.onNodeWithText("No configured providers").assertIsDisplayed()
            compose.runOnIdle { assertEquals(1, cancellations) }
        } finally { result.cancel() }
    }

    @Test
    fun remountingConnectionKeepsTheRetainedViewModelsUnfinishedEdit() {
        val original = BackupConnection("saved.example.com", "22", "user", "password", "/backups")
        val store = object : com.zoffl.mybot.settings.BackupConnectionStore {
            override suspend fun load() = original
            override suspend fun save(connection: BackupConnection) {}
        }
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            val model = androidx.lifecycle.viewmodel.compose.viewModel {
                com.zoffl.mybot.ui.settings.backupconnection.BackupConnectionViewModel(store)
            }
            androidx.compose.material3.MaterialTheme {
                com.zoffl.mybot.ui.settings.backupconnection.BackupConnectionScreen(
                    onBack = {}, store = store, model = model)
            }
        }
        openBackupField("Backup host").performTextReplacement("unfinished.example.com")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(
            SemanticsProperties.InputText, AnnotatedString("unfinished.example.com")))
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        assertBackupField("Backup host", original.host)
    }

    @Test
    fun cancelAndSystemBackDiscardBackupDrafts() {
        val original = BackupConnection("saved.example.com", "22", "user", "password", "/backups")
        var saves = 0
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadBackup = { original },
                saveBackup = { saves++ },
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
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadBackup = { original },
                saveBackup = { saved = it },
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
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.runOnIdle { assertEquals(original.copy(host = "draft.example.com"), saved) }
    }

    @Test
    fun backupIsSavedWithoutAnApiKeyAndLoadedAgain() {
        var saved = BackupConnection()
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadBackup = { saved },
                saveBackup = { saved = it },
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
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadBackup = { original },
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
    fun cachedModelsRemainSelectableWhileRefreshIsPending() {
        val first = com.zoffl.mybot.settings.AvailableModel("native", "first", "First model")
        val second = com.zoffl.mybot.settings.AvailableModel("native", "second", "Second model")
        var catalog = com.zoffl.mybot.settings.ProviderCatalog(models = listOf(first, second), defaultModel = first.ref)
        val refresh = CompletableDeferred<com.zoffl.mybot.settings.ProviderCatalog>()
        var selected = first.ref
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadProviders = { catalog },
                refreshProviders = { refresh.await() },
                setDefaultModel = { model -> selected = model; catalog = catalog.copy(defaultModel = model); catalog },
                loadBackup = { BackupConnection() },
            )
        }
        try {
            openSettings()
            compose.onNodeWithText("Providers and models").performClick()
            openDefaultModel()
            compose.onNodeWithText("First model").assertIsSelected()
            compose.onNodeWithText("Second model").assertIsEnabled().performClick().assertIsSelected()
            compose.runOnIdle {
                assertEquals(second.ref, selected)
                assertEquals(false, refresh.isCompleted)
            }
            compose.onNodeWithContentDescription("Back").assertIsEnabled().performClick()
            compose.onNodeWithText("Second model").assertIsDisplayed()
        } finally { refresh.cancel() }
    }

    @Test
    fun aWorkerFailureStopsRefreshWithoutDiscardingModels() {
        val model = com.zoffl.mybot.settings.AvailableModel("native", "model", "Native model")
        val catalog = mutableStateOf(com.zoffl.mybot.settings.ProviderCatalog(models = listOf(model), refreshing = true))
        val failure = mutableStateOf<String?>(null)
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready, sessionId = "session", model = model.ref), providerCatalog = catalog.value)),
                providerFailure = failure.value,
                onSend = {},
                loadProviders = { catalog.value },
                loadBackup = { BackupConnection() },
            )
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        openDefaultModel()
        compose.onNodeWithText("Refreshing model catalogs...").assertIsDisplayed()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        compose.onNodeWithText("Native model").assertIsEnabled()
        compose.runOnIdle {
            catalog.value = catalog.value.copy(refreshing = false)
            failure.value = "Native worker disconnected."
        }
        compose.onNodeWithText("Refreshing model catalogs...").assertDoesNotExist()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertDoesNotExist()
        compose.onNodeWithText("Native model").assertIsDisplayed()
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
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadBackup = { original },
                saveBackup = { saves++ },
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
    fun backupRejectsRunningActionsWithoutStartingATransfer() {
        val state = mutableStateOf(ChatState(phase = ChatPhase.Starting))
        var backups = 0
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = state.value)),
                onSend = {},
                onBackup = { backups++; "backup.tar.gz" },
                loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
            )
        }
        openSettings()
        for (phase in listOf(ChatPhase.Starting, ChatPhase.Responding)) {
            compose.runOnIdle { state.value = ChatState(phase = phase) }
            compose.onNodeWithText("Back up now").performScrollTo().performClick()
            compose.onNodeWithText("Actions are running. Wait until they finish before backing up.")
                .performScrollTo().assertExists()
            compose.runOnIdle { assertEquals(0, backups) }
        }
    }

    @Test
    fun backupRunsWithoutSavingDraftsAndKeepsSettingsOpen() {
        var backups = 0
        var saves = 0
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadBackup = { BackupConnection("saved.example.com", "21", "user", "password", "/backups") },
                saveBackup = { saves++ },
                onBackup = { backups++; "backup.tar.gz" },
            )
        }
        openSettings()
        compose.onNodeWithText("Connection").performClick()
        editBackupField("Backup host", "")
        closeSoftKeyboard()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Back up now").performScrollTo().performClick()
        compose.onNodeWithText("Backup saved as backup.tar.gz.").performScrollTo().assertExists()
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
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                onBackup = {
                backups++
                if (backups == 1) error("secret-password")
                "retried-backup.tar.gz"
            },
                loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
            )
        }
        openSettings()
        compose.onNodeWithText("Back up now").performScrollTo().performClick()
        compose.onNodeWithText("Could not complete the backup. Check the saved connection and try again.")
            .performScrollTo().assertExists()
        compose.onNodeWithText("secret-password", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithText("Backup saved as retried-backup.tar.gz.").performScrollTo().assertExists()
        compose.runOnIdle { assertEquals(2, backups) }
    }

    @Test
    fun backupDisablesSettingsAndBackUntilItFinishes() {
        val result = CompletableDeferred<String>()
        var backups = 0
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                onBackup = { backups++; result.await() },
                loadBackup = { com.zoffl.mybot.settings.BackupConnection() },
            )
        }
        openSettings()
        compose.onNodeWithText("Back up now").performScrollTo().performClick()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Backing up...").performScrollTo().assertExists()
        for (label in listOf("Providers and models", "Device control", "Connection")) {
            compose.onNode(hasText(label) and hasClickAction()).performScrollTo().assertIsNotEnabled()
        }
        compose.onNodeWithContentDescription("Back").assertIsNotEnabled()
        pressBack()
        compose.onNodeWithText("Back up now").assertIsNotEnabled()
        compose.onNodeWithText("Backing up...").assertExists()
        compose.runOnIdle {
            assertEquals(1, backups)
            result.complete("completed-backup.tar.gz")
        }
        compose.onNodeWithText("Backup saved as completed-backup.tar.gz.").performScrollTo().assertExists()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsEnabled()
        compose.onNodeWithContentDescription("Back").assertIsEnabled()
    }
}
