package com.zoffl.android.bot

import android.app.Application
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import android.app.Activity
import android.app.Instrumentation.ActivityResult
import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.espresso.intent.matcher.IntentMatchers.hasData
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.Matchers.allOf
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.gateway.settings.AuthOption
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.ProviderAuthLinkMode
import com.zoffl.android.bot.stateful.settings.ActiveAuthPrompt
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderMethod
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.ui.Destination
import com.zoffl.android.bot.ui.settings.SettingsDestination
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class ProviderUiBoundaryTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test
    fun aStaleDefaultModelAndItsSelectionErrorRemainVisible() {
        val catalog = ProviderCatalog(defaultModel = ModelRef("removed-provider", "removed-model"),
            selectionError = "The selected model is no longer available.")
        compose.setContent {
            TestApp(components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {}, loadProviders = { Result.Success(catalog) },
                initialDestination = Destination.Settings(SettingsDestination.Providers()))
        }
        compose.onNodeWithText("removed-model").assertIsDisplayed()
        compose.onNodeWithText("removed-provider").assertIsDisplayed()
        compose.onNodeWithText("The selected model is no longer available.").assertIsDisplayed()
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("The selected model is no longer available.").assertIsDisplayed()
    }

    @Test
    fun choosingANoninteractiveMethodShowsItsSetupAndReturnsToTheMethodChooser() {
        val provider = ModelProvider("native", "Native", true, listOf(
            ProviderMethod("oauth", "Account", "", true),
            ProviderMethod("api_key", "Environment", "Use the environment", false),
        ), null)
        compose.setContent {
            TestApp(components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {}, loadProviders = { Result.Success(ProviderCatalog(providers = listOf(provider))) },
                initialDestination = Destination.Settings(SettingsDestination.Providers()))
        }
        compose.onNodeWithText("Native").performClick()
        compose.onNodeWithText("Environment").performClick()
        compose.onNodeWithText("Native setup").assertIsDisplayed()
        val instructions = compose.onAllNodesWithText("Use the environment")
        instructions.assertCountEquals(2)
        instructions[0].assertIsDisplayed()
        instructions[1].assertIsDisplayed()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Select an authentication method for Native").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Add provider").assertIsDisplayed()
    }

    @Test
    fun removingAProviderWhileItsSetupIsOpenKeepsTheCloseActionAvailable() {
        val provider = ModelProvider("native", "Native", true,
            listOf(ProviderMethod("api_key", "Environment", "Use the environment", false)), null)
        val service = TestComponents(TestComponentState(chat = ChatState.Ready()))
        compose.setContent {
            TestApp(components = service, onSend = {},
                loadProviders = { Result.Success(ProviderCatalog(providers = listOf(provider))) },
                initialDestination = Destination.Settings(SettingsDestination.Providers()))
        }
        compose.onNodeWithText("Native").performClick()
        compose.onNodeWithText("Native setup").assertIsDisplayed()
        compose.runOnIdle { service.publishCatalog(ProviderCatalog()) }
        compose.onNodeWithText("Provider settings").assertIsDisplayed()
        compose.onNodeWithText("This provider setup is no longer available.").assertIsDisplayed()
        compose.onNodeWithText("Use the environment").assertDoesNotExist()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Add provider").assertIsDisplayed()
    }

    @Test
    fun openingTheDeviceCodeBrowserCopiesItsCodeAndLaunchesTheDisplayedUrl() {
        val auth = mutableStateOf<ProviderAuthState>(ProviderAuthState.Idle)
        val pending = CompletableDeferred<ProviderCatalog>()
        val provider = ModelProvider("native", "Native", false,
            listOf(ProviderMethod("oauth", "Account", "", true)), null)
        val url = "https://example.com/device"
        val browser = allOf(hasAction(Intent.ACTION_VIEW), hasData(url))
        Intents.init()
        try {
            Intents.intending(browser).respondWith(ActivityResult(Activity.RESULT_OK, null))
            compose.setContent {
                TestApp(components = rememberComponents(TestComponentState(chat = ChatState.Ready())), onSend = {},
                    providerAuth = auth.value,
                    loadProviders = { Result.Success(ProviderCatalog(providers = listOf(provider))) },
                    loginProvider = { _, _ ->
                        auth.value = ProviderAuthState.Active(sessionToken = "test", linkMode = ProviderAuthLinkMode.DeviceCode, userCode = "ABCD-1234",
                            url = url, message = UiText.Literal("Approve the displayed code."))
                        Result.Success(pending.await())
                    },
                    initialDestination = Destination.Settings(SettingsDestination.Providers()))
            }
            compose.onNodeWithText("Add provider").performClick()
            compose.onNodeWithText("Native").performClick()
            compose.onNodeWithText("Connect").performClick()
            compose.onNodeWithText("ABCD-1234").assertIsDisplayed()
            compose.onNodeWithText(url).assertIsDisplayed()
            compose.onNodeWithText("Open browser").performClick()
            compose.onNodeWithText("Code copied to clipboard").assertIsDisplayed()
            Intents.intended(browser)
            val clipboard = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(ClipboardManager::class.java)
            compose.runOnIdle { assertEquals("ABCD-1234", clipboard.primaryClip!!.getItemAt(0).text.toString()) }
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Connect").assertIsDisplayed()
        } finally {
            pending.cancel()
            Intents.release()
        }
    }

    @Test
    fun removingAProviderWhileChoosingItsMethodKeepsCancellationAvailable() {
        val provider = ModelProvider("native", "Native", true, listOf(
            ProviderMethod("oauth", "Account", "", true),
            ProviderMethod("api_key", "Environment", "Use the environment", false),
        ), null)
        val service = TestComponents(TestComponentState(chat = ChatState.Ready()))
        compose.setContent {
            TestApp(components = service, onSend = {},
                loadProviders = { Result.Success(ProviderCatalog(providers = listOf(provider))) },
                initialDestination = Destination.Settings(SettingsDestination.Providers()))
        }
        compose.onNodeWithText("Native").performClick()
        compose.onNodeWithText("Select an authentication method for Native").assertIsDisplayed()
        compose.runOnIdle { service.publishCatalog(ProviderCatalog()) }
        compose.onNodeWithText("Provider settings").assertIsDisplayed()
        compose.onNodeWithText("This provider is no longer available.").assertIsDisplayed()
        compose.onNodeWithText("Account").assertDoesNotExist()
        compose.onNodeWithText("Environment").assertDoesNotExist()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("This provider is no longer available.").assertDoesNotExist()
        compose.onNodeWithText("Add provider").assertIsDisplayed()
    }

    @Test
    fun removingASetupMethodKeepsItsProviderAndCloseAction() {
        val method = ProviderMethod("api_key", "Environment", "Use the environment", false)
        val provider = ModelProvider("native", "Native", true, listOf(method), null)
        val service = TestComponents(TestComponentState(chat = ChatState.Ready()))
        compose.setContent {
            TestApp(components = service, onSend = {},
                loadProviders = { Result.Success(ProviderCatalog(providers = listOf(provider))) },
                initialDestination = Destination.Settings(SettingsDestination.Providers()))
        }
        compose.onNodeWithText("Native").performClick()
        compose.onNodeWithText("Use the environment").assertIsDisplayed()
        compose.runOnIdle { service.publishCatalog(ProviderCatalog(providers = listOf(provider.copy(methods = emptyList())))) }
        compose.onNodeWithText("Native setup").assertIsDisplayed()
        compose.onNodeWithText("This provider setup is no longer available.").assertIsDisplayed()
        compose.onNodeWithText("Use the environment").assertDoesNotExist()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("This provider setup is no longer available.").assertDoesNotExist()
        compose.onNodeWithText("Native").assertIsDisplayed()
    }

    @Test
    fun accountChoicesSubmitTheirIdentifiersWithoutShowingATextResponse() {
        val auth = mutableStateOf<ProviderAuthState>(ProviderAuthState.Idle)
        val pending = CompletableDeferred<ProviderCatalog>()
        val provider = ModelProvider("native", "Native", false,
            listOf(ProviderMethod("oauth", "Account", "", true)), null)
        val catalog = ProviderCatalog(providers = listOf(provider))
        var response: String? = null
        compose.setContent {
            TestApp(components = rememberComponents(TestComponentState(chat = ChatState.Ready())), onSend = {}, providerAuth = auth.value,
                loadProviders = { Result.Success(catalog) },
                loginProvider = { _, _ ->
                    auth.value = ProviderAuthState.Active(sessionToken = "test", activePrompt = ActiveAuthPrompt("p1", AuthPrompt.Select("Choose an account",
                        options = listOf(AuthOption("personal", "Personal account"), AuthOption("organization", "Organization account")))))
                    Result.Success(pending.await())
                },
                respondToAuth = { value -> response = value; Result.Success(Unit) },
                initialDestination = Destination.Settings(SettingsDestination.Providers()))
        }
        try {
            compose.onNodeWithText("Add provider").performClick()
            compose.onNodeWithText("Native").performClick()
            compose.onNodeWithText("Connect").performClick()
            compose.onNodeWithText("Choose an account").assertIsDisplayed()
            compose.onNodeWithText("Response").assertDoesNotExist()
            compose.onNodeWithText("Continue").assertIsNotEnabled()
            compose.onNodeWithText("Organization account").performClick()
            compose.runOnIdle { assertEquals("organization", response) }
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Connect").assertIsDisplayed()
        } finally { pending.cancel() }
    }

    @Test
    fun rejectedSignInShowsTheErrorAndLeavesCancellationAvailable() {
        val provider = ModelProvider("native", "Native", false,
            listOf(ProviderMethod("oauth", "Account", "", true)), null)
        compose.setContent {
            TestApp(components = rememberComponents(TestComponentState(chat = ChatState.Ready())), onSend = {},
                loadProviders = { Result.Success(ProviderCatalog(providers = listOf(provider))) },
                loginProvider = { _, _ -> Result.Failure("The provider rejected the sign-in.") },
                initialDestination = Destination.Settings(SettingsDestination.Providers()))
        }
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("Native").performClick()
        compose.onNodeWithText("Connect").performClick()
        compose.onNodeWithText("The provider rejected the sign-in.").assertIsDisplayed()
        compose.onNodeWithTag("loading-layer").assertDoesNotExist()
        compose.onNodeWithText("Continue").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("The provider rejected the sign-in.").assertDoesNotExist()
        compose.onNodeWithText("Connect").assertIsDisplayed()
    }
}
