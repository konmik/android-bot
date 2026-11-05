package com.zoffl.mybot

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
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.gateway.settings.AuthOption
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderMethod
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.settings.SettingsDestination
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ProviderUiBoundaryTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun aStaleDefaultModelAndItsSelectionErrorRemainVisible() {
        val catalog = ProviderCatalog(defaultModel = ModelRef("removed-provider", "removed-model"),
            selectionError = "The selected model is no longer available.")
        compose.setContent {
            TestApp(components = rememberComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {}, loadProviders = { Result.Success(catalog) },
                initialDestination = Destination.Settings(SettingsDestination.Providers()))
        }
        compose.onNodeWithText("removed-model").assertIsDisplayed()
        compose.onNodeWithText("removed-provider").assertIsDisplayed()
        compose.onNodeWithText("The selected model is no longer available.").assertIsDisplayed()
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("The selected model is no longer available.").assertIsDisplayed()
    }

    @Test
    fun choosingANoninteractiveMethodShowsItsSetupAndReturnsToTheMethodChooser() {
        val provider = ModelProvider("native", "Native", true, listOf(
            ProviderMethod("oauth", "Account", "", true),
            ProviderMethod("api_key", "Environment", "Use the environment", false),
        ), null)
        compose.setContent {
            TestApp(components = rememberComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready))),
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
        compose.onNodeWithText("Select authentication method for Native:").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Add provider").assertIsDisplayed()
    }

    @Test
    fun removingAProviderWhileItsSetupIsOpenKeepsTheCloseActionAvailable() {
        val provider = ModelProvider("native", "Native", true,
            listOf(ProviderMethod("api_key", "Environment", "Use the environment", false)), null)
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready)))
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
        val auth = mutableStateOf(ProviderAuthState())
        val pending = CompletableDeferred<ProviderCatalog>()
        val provider = ModelProvider("native", "Native", false,
            listOf(ProviderMethod("oauth", "Account", "", true)), null)
        val url = "https://example.com/device"
        val browser = allOf(hasAction(Intent.ACTION_VIEW), hasData(url))
        Intents.init()
        try {
            Intents.intending(browser).respondWith(ActivityResult(Activity.RESULT_OK, null))
            compose.setContent {
                TestApp(components = rememberComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready))), onSend = {},
                    providerAuth = auth.value,
                    loadProviders = { Result.Success(ProviderCatalog(providers = listOf(provider))) },
                    loginProvider = { _, _ ->
                        auth.value = ProviderAuthState(running = true, eventType = "device_code", userCode = "ABCD-1234",
                            url = url, message = "Approve the displayed code.")
                        Result.Success(pending.await())
                    },
                    initialDestination = Destination.Settings(SettingsDestination.Providers()))
            }
            compose.onNodeWithText("Add provider").performClick()
            compose.onNodeWithText("Sign in with an account").performClick()
            compose.onNodeWithText("Native").performClick()
            compose.onNodeWithText("Save").performClick()
            compose.onNodeWithText("ABCD-1234").assertIsDisplayed()
            compose.onNodeWithText(url).assertIsDisplayed()
            compose.onNodeWithText("Open browser").performClick()
            compose.onNodeWithText("Code copied to clipboard").assertIsDisplayed()
            Intents.intended(browser)
            val clipboard = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(ClipboardManager::class.java)
            compose.runOnIdle { assertEquals("ABCD-1234", clipboard.primaryClip!!.getItemAt(0).text.toString()) }
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithContentDescription("Search providers").assertIsDisplayed()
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
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready)))
        compose.setContent {
            TestApp(components = service, onSend = {},
                loadProviders = { Result.Success(ProviderCatalog(providers = listOf(provider))) },
                initialDestination = Destination.Settings(SettingsDestination.Providers()))
        }
        compose.onNodeWithText("Native").performClick()
        compose.onNodeWithText("Select authentication method for Native:").assertIsDisplayed()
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
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready)))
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
        val auth = mutableStateOf(ProviderAuthState())
        val pending = CompletableDeferred<ProviderCatalog>()
        val provider = ModelProvider("native", "Native", false,
            listOf(ProviderMethod("oauth", "Account", "", true)), null)
        val catalog = ProviderCatalog(providers = listOf(provider))
        var response: Pair<String, String>? = null
        compose.setContent {
            TestApp(components = rememberComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready))), onSend = {}, providerAuth = auth.value,
                loadProviders = { Result.Success(catalog) },
                loginProvider = { _, _ ->
                    auth.value = ProviderAuthState(running = true, prompt = AuthPrompt("account", "select", "Choose an account",
                        options = listOf(AuthOption("personal", "Personal account"), AuthOption("organization", "Organization account"))))
                    Result.Success(pending.await())
                },
                respondToAuth = { id, value -> response = id to value; Result.Success(Unit) },
                initialDestination = Destination.Settings(SettingsDestination.Providers()))
        }
        try {
            compose.onNodeWithText("Add provider").performClick()
            compose.onNodeWithText("Sign in with an account").performClick()
            compose.onNodeWithText("Native").performClick()
            compose.onNodeWithText("Save").performClick()
            compose.onNodeWithText("Choose an account").assertIsDisplayed()
            compose.onNodeWithText("Response").assertDoesNotExist()
            compose.onNodeWithText("Continue").assertIsNotEnabled()
            compose.onNodeWithText("Organization account").performClick()
            compose.runOnIdle { assertEquals("account" to "organization", response) }
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithContentDescription("Search providers").assertIsDisplayed()
        } finally { pending.cancel() }
    }

    @Test
    fun rejectedSignInShowsTheErrorAndLeavesCancellationAvailable() {
        val provider = ModelProvider("native", "Native", false,
            listOf(ProviderMethod("oauth", "Account", "", true)), null)
        compose.setContent {
            TestApp(components = rememberComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready))), onSend = {},
                loadProviders = { Result.Success(ProviderCatalog(providers = listOf(provider))) },
                loginProvider = { _, _ -> Result.Failure("The provider rejected the sign-in.") },
                initialDestination = Destination.Settings(SettingsDestination.Providers()))
        }
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("Sign in with an account").performClick()
        compose.onNodeWithText("Native").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("The provider rejected the sign-in.").assertIsDisplayed()
        compose.onNodeWithTag("loading-layer").assertDoesNotExist()
        compose.onNodeWithText("Continue").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("The provider rejected the sign-in.").assertDoesNotExist()
        compose.onNodeWithContentDescription("Search providers").assertIsDisplayed()
    }
}
