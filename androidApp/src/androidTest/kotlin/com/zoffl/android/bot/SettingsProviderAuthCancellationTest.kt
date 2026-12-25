package com.zoffl.android.bot

import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.espresso.Espresso.pressBack
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.TestApp as App
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.stateful.settings.ActiveAuthPrompt
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SettingsProviderAuthCancellationTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun providerLoginMasksSecretsAndCanBeCancelled() {
        val auth = mutableStateOf<ProviderAuthState>(ProviderAuthState.Idle)
        val result = CompletableDeferred<ProviderCatalog>()
        val catalog = ProviderCatalog(providers = listOf(
            settingsProvider("openai", "OpenAI", false, listOf(settingsProviderMethod("api_key", "OpenAI API key"))),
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
                        auth.value = ProviderAuthState.Active(sessionToken = "test",
                            activePrompt = ActiveAuthPrompt("p1", AuthPrompt.Input(AuthInputKind.Secret, "Enter your API key")))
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
        compose.openSettings()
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
            settingsProvider("openai", "OpenAI", false,
                listOf(settingsProviderMethod("oauth", "Browser login"))),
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
                        auth.value = ProviderAuthState.Active(sessionToken = "test",
                            message = UiText.Literal("Complete authentication in your browser. ".repeat(30)),
                            url = "https://example.com/authenticate?token=" + "a".repeat(250),
                            activePrompt = ActiveAuthPrompt("p1", AuthPrompt.Input(AuthInputKind.Text, "Enter the code from your browser")))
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
        compose.openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").performScrollTo().performClick()
        compose.onNodeWithText("OpenAI").performClick()
        compose.onNodeWithText("Connect").performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.captureDialog("settings-auth-method-dialog.png")

        compose.onNodeWithText("Response").performScrollTo().performClick().performTextInput("123456")
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val serviceInfo = automation.serviceInfo
        val flags = serviceInfo.flags
        try {
            serviceInfo.flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            automation.serviceInfo = serviceInfo
            compose.waitUntil(5_000) { automation.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
            compose.captureDialog("settings-auth-dialog.png")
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
            settingsProvider("provider-id", "Example provider", false,
                listOf(settingsProviderMethod("api_key", "API key"))),
        ))
        compose.setContent { App(
            components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
            onSend = {},
            loadProviders = loadProviders@{ Result.Success(catalog) },
            queryProviders = queryProviders@{ query -> Result.Success(catalog.copy(providerMatches = if (query.providerSearch == "missing") emptyList() else listOf("provider-id"))) },
            loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
        ) }
        compose.openSettings()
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
        val provider = settingsProvider("openai", "OpenAI", false,
            listOf(settingsProviderMethod("api_key", "OpenAI API key")))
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
                    auth.value = ProviderAuthState.Active(sessionToken = "test", activePrompt = ActiveAuthPrompt("p1", AuthPrompt.Input(AuthInputKind.Secret, "Enter your API key")))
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
        compose.openSettings()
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
        val provider = settingsProvider("openai", "OpenAI", false,
            listOf(settingsProviderMethod("api_key", "OpenAI API key")))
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
                    auth.value = ProviderAuthState.Active(sessionToken = "test", activePrompt = ActiveAuthPrompt("p1", AuthPrompt.Input(AuthInputKind.Secret, "Enter your API key")))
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
            compose.openSettings()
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
}
