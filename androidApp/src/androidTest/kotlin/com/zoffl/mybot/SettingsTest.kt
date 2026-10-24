package com.zoffl.mybot

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.Role
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.Espresso.closeSoftKeyboard
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.ui.App
import com.zoffl.mybot.settings.BackupConnection
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SettingsTest {
    @get:Rule
    val compose = createComposeRule()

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
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Settings").performClick()
        compose.waitForIdle()
    }

    private fun openBackupField(label: String): SemanticsNodeInteraction {
        compose.onNodeWithText(label).performScrollTo().performClick()
        return compose.onNode(hasSetTextAction())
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
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
    }

    @Test
    fun returningFromConnectionKeepsTheHomeScrollPosition() {
        compose.setContent {
            Box(Modifier.height(500.dp)) {
                App(ChatState(phase = ChatPhase.Ready), {})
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
    fun settingsStartsLoadingBeforeTheDrawerFinishesClosing() {
        var loads = 0
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, loadProviders = { loads++; com.zoffl.mybot.settings.ProviderCatalog() })
        }
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("Settings").performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle { assertEquals(1, loads) }
            compose.onNodeWithContentDescription("Back").assertExists()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun defaultModelCanBeChosenFromAuthenticatedProviders() {
        val first = com.zoffl.mybot.settings.AvailableModel("openai", "first", "First model")
        val second = com.zoffl.mybot.settings.AvailableModel("anthropic", "second", "Second model")
        var catalog = com.zoffl.mybot.settings.ProviderCatalog(models = listOf(first, second), defaultModel = first.ref)
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, loadProviders = { catalog }, setDefaultModel = { ref ->
                catalog = catalog.copy(defaultModel = ref)
                catalog
            })
        }
        openSettings()
        compose.onNodeWithText("First model / openai").assertIsDisplayed()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("First model / openai").performScrollTo().assertExists()
        compose.onNodeWithText("Choose default model").performScrollTo().performClick()
        compose.onNodeWithText("Second model").performClick()
        compose.onNodeWithText("Second model / anthropic").performScrollTo().assertExists()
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
            App(ChatState(phase = ChatPhase.Ready), {}, loadProviders = { catalog }, setDefaultModel = { ref ->
                catalog = catalog.copy(defaultModel = ref)
                catalog
            })
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Choose default model").performScrollTo().performClick()
        compose.onNodeWithText("First model").assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
        compose.onNodeWithText("Second model").assertIsNotSelected()
        compose.onNodeWithText("Search models").performTextReplacement("ANTHROPIC")
        compose.onNodeWithText("First model").assertDoesNotExist()
        compose.onNodeWithText("Second model").assertIsDisplayed()
        compose.onNodeWithText("Search models").performTextReplacement("FIRST-ID")
        compose.onNodeWithText("First model").assertIsSelected()
        compose.onNodeWithText("Second model").assertDoesNotExist()
        compose.onNodeWithText("Search models").performTextReplacement("SeCoNd MoDeL")
        compose.onNodeWithText("Second model").assertIsDisplayed()
        compose.onNodeWithText("Search models").performTextReplacement("missing-model")
        compose.onNodeWithText("No models found.").assertIsDisplayed()
        compose.onNodeWithText("Second model").assertDoesNotExist()
        compose.onNodeWithText("Search models").performTextReplacement("")
        compose.onNodeWithText("No models found.").assertDoesNotExist()
        compose.onNodeWithText("First model").assertIsSelected()
        compose.onNodeWithText("Second model").performClick()
        compose.onNodeWithText("Choose model").assertDoesNotExist()
        compose.runOnIdle { assertEquals(second.ref, catalog.defaultModel) }
    }

    @Test
    fun providerLoginMasksSecretsAndCanBeCancelled() {
        val auth = mutableStateOf(com.zoffl.mybot.settings.ProviderAuthState())
        val result = CompletableDeferred<com.zoffl.mybot.settings.ProviderCatalog>()
        val catalog = com.zoffl.mybot.settings.ProviderCatalog(providers = listOf(
            com.zoffl.mybot.settings.ModelProvider("openai", "OpenAI", false, listOf(com.zoffl.mybot.settings.ProviderMethod("api_key", "OpenAI API key"))),
        ))
        var cancellations = 0
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, loadProviders = { catalog },
                loginProvider = { provider, method ->
                    assertEquals("openai", provider)
                    assertEquals("api_key", method)
                    auth.value = com.zoffl.mybot.settings.ProviderAuthState(running = true,
                        prompt = com.zoffl.mybot.settings.AuthPrompt("prompt", "secret", "Enter your API key"))
                    result.await()
                }, providerAuth = auth.value, cancelAuth = {
                    cancellations++
                    auth.value = com.zoffl.mybot.settings.ProviderAuthState()
                    result.complete(catalog)
                })
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Authenticate provider").performScrollTo().performClick()
        compose.onNodeWithText("OpenAI").performClick()
        compose.onNodeWithText("OpenAI API key").performClick()
        compose.onNodeWithText("API key").assert(SemanticsMatcher.expectValue(SemanticsProperties.Password, Unit))
        compose.onNodeWithText("API key").performTextInput("private-provider-key")
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Enter your API key").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, cancellations) }
    }

    @Test
    fun longAuthenticationKeepsResponseAndActionsReachableWithKeyboard() {
        val auth = mutableStateOf(com.zoffl.mybot.settings.ProviderAuthState())
        val result = CompletableDeferred<com.zoffl.mybot.settings.ProviderCatalog>()
        val catalog = com.zoffl.mybot.settings.ProviderCatalog(providers = listOf(
            com.zoffl.mybot.settings.ModelProvider("openai", "OpenAI", false,
                listOf(com.zoffl.mybot.settings.ProviderMethod("browser", "Browser login"))),
        ))
        var response: Pair<String, String>? = null
        var cancellations = 0
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, loadProviders = { catalog },
                loginProvider = { _, _ ->
                    auth.value = com.zoffl.mybot.settings.ProviderAuthState(running = true,
                        message = "Complete authentication in your browser. ".repeat(30),
                        url = "https://example.com/authenticate?token=" + "a".repeat(250),
                        prompt = com.zoffl.mybot.settings.AuthPrompt("browser-code", "input", "Enter the code from your browser"))
                    result.await()
                }, providerAuth = auth.value,
                respondToAuth = { id, value -> response = id to value },
                cancelAuth = {
                    cancellations++
                    auth.value = com.zoffl.mybot.settings.ProviderAuthState()
                    result.complete(catalog)
                })
        }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Authenticate provider").performScrollTo().performClick()
        compose.onNodeWithText("OpenAI").performClick()
        captureDialog("settings-auth-method-dialog.png")
        compose.onNodeWithText("Browser login").performClick()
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
            com.zoffl.mybot.settings.ModelProvider("provider-id", "Example provider", false,
                listOf(com.zoffl.mybot.settings.ProviderMethod("key", "API key"))),
        ))
        compose.setContent { App(ChatState(phase = ChatPhase.Ready), {}, loadProviders = { catalog }) }
        openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Authenticate provider").performScrollTo().performClick()
        compose.onNodeWithText("Search providers").performTextReplacement("missing")
        compose.onNodeWithText("No providers found.").assertIsDisplayed()
        compose.onNodeWithText("Search providers").performTextReplacement("PROVIDER-ID")
        compose.onNodeWithText("Example provider").assertIsDisplayed().performClick()
        compose.onNodeWithText("API key").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
    }

    @Test
    fun providerLoginUpdatesHomeAndBlocksBackWhileAuthenticating() {
        val model = com.zoffl.mybot.settings.AvailableModel("openai", "first", "First model")
        val provider = com.zoffl.mybot.settings.ModelProvider("openai", "OpenAI", false,
            listOf(com.zoffl.mybot.settings.ProviderMethod("api_key", "OpenAI API key")))
        val catalog = com.zoffl.mybot.settings.ProviderCatalog(providers = listOf(provider))
        val result = CompletableDeferred<com.zoffl.mybot.settings.ProviderCatalog>()
        var loads = 0
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, loadProviders = { loads++; catalog },
                loginProvider = { _, _ -> result.await() },
                backHandler = { enabled, onBack -> BackHandler(enabled, onBack) })
        }
        openSettings()
        compose.onNodeWithText("No authenticated providers").assertIsDisplayed()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Authenticate provider").performClick()
        compose.onNodeWithText("OpenAI").performClick()
        compose.onNodeWithText("OpenAI API key").performClick()
        compose.onNodeWithContentDescription("Back").assertIsNotEnabled()
        pressBack()
        compose.onNodeWithText("Connection").assertDoesNotExist()
        compose.runOnIdle {
            result.complete(catalog.copy(providers = listOf(provider.copy(authenticated = true)),
                models = listOf(model), defaultModel = model.ref))
        }
        compose.onNodeWithText("OpenAI").assertIsDisplayed()
        compose.onNodeWithText("Authenticated").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("First model / OpenAI").assertIsDisplayed()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("OpenAI").assertIsDisplayed()
        compose.onNodeWithText("Authenticated").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, loads) }
    }

    @Test
    fun cancelAndSystemBackDiscardBackupDrafts() {
        val original = BackupConnection("saved.example.com", "22", "user", "password", "/backups")
        var saves = 0
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, loadBackup = { original },
                saveBackup = { saves++ },
                backHandler = { enabled, onBack -> BackHandler(enabled, onBack) })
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
            App(ChatState(phase = ChatPhase.Ready), {}, loadBackup = { original }, saveBackup = { saved = it })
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
        compose.onNodeWithText("Save backup").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(original.copy(host = "draft.example.com"), saved) }
    }

    @Test
    fun chatChoosesModelsAndDisablesSelectionDuringAResponse() {
        val first = com.zoffl.mybot.settings.ModelRef("openai", "first")
        val second = com.zoffl.mybot.settings.ModelRef("anthropic", "second")
        val state = mutableStateOf(ChatState(phase = ChatPhase.Ready, model = first))
        compose.setContent {
            App(state.value, {}, loadProviders = { com.zoffl.mybot.settings.ProviderCatalog(models = listOf(
                com.zoffl.mybot.settings.AvailableModel(first.provider, first.modelId, "First model"),
                com.zoffl.mybot.settings.AvailableModel(second.provider, second.modelId, "Second model"),
            )) }, onSelectModel = { state.value = state.value.copy(model = it) })
        }
        compose.onNodeWithText("Open chat").performClick()
        compose.onNodeWithText("Model").assertIsEnabled().performClick()
        compose.onNodeWithText("Second model").performClick()
        compose.onNodeWithText("second / anthropic").assertExists()
        compose.onNodeWithText("Model").assertExists()
        compose.runOnIdle { state.value = state.value.copy(phase = ChatPhase.Responding) }
        compose.onNodeWithText("Model").assertIsNotEnabled()
    }

    @Test
    fun backupIsSavedWithoutAnApiKeyAndLoadedAgain() {
        var saved = BackupConnection()
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {},
                loadBackup = { saved }, saveBackup = { saved = it })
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
        compose.onNodeWithText("Backup settings saved.").assertExists()
        compose.runOnIdle {
            assertEquals(BackupConnection("backup.example.com", "2022", "test-user", "test-password", "/backups"), saved)
        }
        compose.onNodeWithText("Connection").performClick()
        assertBackupField("Backup host", "backup.example.com")
        assertBackupField("Backup password", "test-password")
        compose.onNodeWithText("test-password", substring = true).assertDoesNotExist()
    }

    @Test
    fun invalidBackupAndCancelledChangesDoNotOverwriteSavedConnection() {
        val original = BackupConnection("backup.example.com", "21", "test-user", "test-password", "/backups")
        var saves = 0
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {},
                loadBackup = { original }, saveBackup = { saves++ })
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
            App(state.value, {}, onBackup = { backups++; "backup.tar.gz" })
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
            App(ChatState(phase = ChatPhase.Ready), {},
                loadBackup = { BackupConnection("saved.example.com", "21", "user", "password", "/backups") },
                saveBackup = { saves++ },
                onBackup = { backups++; "backup.tar.gz" })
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
            App(ChatState(phase = ChatPhase.Ready), {}, onBackup = {
                backups++
                if (backups == 1) error("secret-password")
                "retried-backup.tar.gz"
            })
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
            App(ChatState(phase = ChatPhase.Ready), {},
                backHandler = { enabled, onBack -> BackHandler(enabled, onBack) },
                onBackup = { backups++; result.await() })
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
