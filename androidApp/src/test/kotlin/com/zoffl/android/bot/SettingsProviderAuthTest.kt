package com.zoffl.android.bot

import android.app.Application
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import android.content.ClipboardManager
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.test.espresso.Espresso.pressBack
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.TestApp as App
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.ProviderAuthLinkMode
import com.zoffl.android.bot.stateful.settings.ActiveAuthPrompt
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderMethod
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class SettingsProviderAuthTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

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
        compose.openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Amazon Bedrock").performClick()
        compose.onNodeWithText("Amazon Bedrock setup").assertIsDisplayed()
        compose.onNodeWithText("AWS credentials").assertIsDisplayed()
        compose.onNodeWithText("Starting sign-in...").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, loginCalls) }
        compose.onNodeWithText("Close").performClick()
    }

    @Test
    fun addProviderChoosesTheProviderBeforeChoosingItsMethod() {
        val catalog = ProviderCatalog(providers = listOf(
            settingsProvider("both", "Example provider", false, listOf(settingsProviderMethod("oauth", "Account"), settingsProviderMethod("api_key", "API key"))),
            settingsProvider("api", "Example API", false, listOf(settingsProviderMethod("api_key", "API key"))),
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
                    auth.value = ProviderAuthState.Active(sessionToken = "test", activePrompt = ActiveAuthPrompt("p1", AuthPrompt.Input(AuthInputKind.Secret, "Enter your API key")))
                    Result.Success(authenticated.await())
                },
                respondToAuth = { answer ->
                    answers.add(answer)
                    if (answers.size == 1) {
                        auth.value = ProviderAuthState.Active(sessionToken = "test", activePrompt = ActiveAuthPrompt("p2", AuthPrompt.Input(AuthInputKind.Text, "Enter an endpoint")))
                    } else {
                        auth.value = ProviderAuthState.Idle
                        authenticated.complete(catalog)
                    }
                    Result.Success(Unit)
                },
                cancelAuth = { auth.value = ProviderAuthState.Idle },
            )
        }
        compose.openSettings()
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
        account.performClick().assertIsSelected()
        keyField.assertDoesNotExist()
        apiKey.performClick().assertIsSelected()
        compose.onNodeWithTag("content-reload-progress").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("both" to "api_key"), logins) }
        keyField.performTextInput("test-key")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("Connect").performClick()
        compose.onNodeWithText("Enter an endpoint").assertIsDisplayed()
        compose.onNodeWithText("Response").performTextInput("test-endpoint")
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
        val provider = settingsProvider("deepseek", "DeepSeek", true,
            listOf(settingsProviderMethod("api_key", "DeepSeek API key")))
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
                            sessionToken = "test",
                            activePrompt = ActiveAuthPrompt("p1", AuthPrompt.Input(AuthInputKind.Secret, "Enter DeepSeek API key")))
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
        compose.openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("DeepSeek").performClick()
        compose.onNodeWithText("Select an authentication method for DeepSeek").assertDoesNotExist()
        compose.onNodeWithText("Enter DeepSeek API key").assertIsDisplayed()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle { assertEquals("deepseek" to "api_key", requested) }
        compose.onNodeWithContentDescription("Back").assertIsEnabled().performClick()
        compose.onNodeWithText("Enter DeepSeek API key").assertDoesNotExist()
        compose.onNodeWithText("Select an authentication method for DeepSeek").assertDoesNotExist()
        compose.onNodeWithText("DeepSeek").assertIsDisplayed()
        compose.onNodeWithText("Add provider").assertIsDisplayed()
    }

    @Test
    fun cancellingAuthenticationReturnsToTheConfiguredProviderMethodChoice() {
        val auth = mutableStateOf<ProviderAuthState>(ProviderAuthState.Idle)
        val result = CompletableDeferred<ProviderCatalog>()
        val provider = settingsProvider("openai", "OpenAI", true, listOf(
            settingsProviderMethod("oauth", "Sign in with ChatGPT"),
            settingsProviderMethod("api_key", "OpenAI API key"),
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
                            sessionToken = "test",
                            activePrompt = ActiveAuthPrompt("p1", AuthPrompt.Input(AuthInputKind.Secret, "Enter OpenAI API key")))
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
        compose.openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("OpenAI").performClick()
        compose.onNodeWithText("Select an authentication method for OpenAI").assertIsDisplayed()
        compose.onNodeWithText("Sign in with ChatGPT").assertIsDisplayed()
        compose.onNodeWithText("OpenAI API key").assertIsDisplayed()
        compose.runOnIdle { assertEquals(null, requested) }
        compose.onNodeWithText("OpenAI API key").performClick()
        compose.onNodeWithText("Enter OpenAI API key").assertIsDisplayed()
        compose.onNodeWithText("API key").assertIsDisplayed()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle { assertEquals("openai" to "api_key", requested) }
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Enter OpenAI API key").assertDoesNotExist()
        compose.onNodeWithText("Select an authentication method for OpenAI").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("OpenAI").assertIsDisplayed()
    }

    @Test
    fun authenticationShowsStartingThenActionableDeviceInstructions() {
        val auth = mutableStateOf<ProviderAuthState>(ProviderAuthState.Idle)
        val result = CompletableDeferred<ProviderCatalog>()
        val catalog = ProviderCatalog(providers = listOf(
            settingsProvider("openai", "OpenAI", false,
                listOf(settingsProviderMethod("oauth", "Sign in with ChatGPT"))),
        ))
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                providerAuth = auth.value,
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
                loginProvider = loginProvider@{ _, _ ->
                    Result.Success(run {
                        auth.value = ProviderAuthState.Active(sessionToken = "test")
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
        compose.openSettings()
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
                sessionToken = "test",
                linkMode = ProviderAuthLinkMode.DeviceCode, userCode = "ABCD-1234", url = url,
                message = UiText.Literal("Approve the code on the provider website."))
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
            auth.value = (auth.value as ProviderAuthState.Active).copy(message = UiText.Literal("Checking approval..."))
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
            settingsProvider("github-copilot", "GitHub Copilot", false,
                listOf(settingsProviderMethod("oauth", "GitHub Copilot"))),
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
                            sessionToken = "test",
                            activePrompt = ActiveAuthPrompt("p1", AuthPrompt.Input(AuthInputKind.Text,
                                "GitHub Enterprise URL/domain (blank for github.com)")))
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
        compose.openSettings()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("GitHub Copilot").performClick()
        compose.onNodeWithText("Connect").performClick()
        compose.onNodeWithText("Sign in").assertIsDisplayed()
        compose.onNodeWithText("GitHub Copilot").assertIsDisplayed()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("Response").performClick().performImeAction()
        compose.runOnIdle { assertEquals("", response) }
        compose.onNodeWithText("Cancel").performClick()
    }
}
