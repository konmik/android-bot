package com.zoffl.android.bot

import android.app.Application
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.RuleChain
import com.zoffl.android.bot.util.Result

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.pressBack
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.stateful.settings.ActiveAuthPrompt
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderMethod
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.TestApp as App
import com.zoffl.android.bot.ui.Destination
import com.zoffl.android.bot.ui.settings.SettingsDestination
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class SettingsNavigationTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    private val catalog = ProviderCatalog(providers = listOf(
        ModelProvider("native", "Native", true, listOf(ProviderMethod("oauth", "Account", "", true)), null),
    ), providerMatches = listOf("native"))

    @Test
    fun defaultBackCanLeaveWhileBackupSettingsAreLoading() {
        val loaded = CompletableDeferred<BackupConnection>()
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {}, loadProviders = { Result.Success(catalog) }, loadBackup = { Result.Success(loaded.await()) },
            )
        }
        try {
            compose.onNodeWithContentDescription("Settings").performClick()
            compose.onNodeWithContentDescription("Back").assertIsEnabled()
            pressBack()
            compose.onNodeWithText("Choose a model").assertIsDisplayed()
            compose.runOnIdle { assertFalse(loaded.isCompleted) }
        } finally { loaded.cancel() }
    }

    @Test
    fun libraryRestorationKeepsTheVisitedPagesAndDefaultBackPath() {
        val restoration = StateRestorationTester(compose)
        val provider = catalog.providers.single()
        val bothMethods = catalog.copy(providers = listOf(provider.copy(
            methods = provider.methods + ProviderMethod("api_key", "API key", "", true),
        )))
        restoration.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                providerAuth = ProviderAuthState.Active(sessionToken = "test", activePrompt = ActiveAuthPrompt("p1", AuthPrompt.Input(AuthInputKind.Secret, "Enter your API key"))),
                onSend = {}, loadProviders = { Result.Success(bothMethods) },
                loginProvider = { _, _ -> awaitCancellation() }, loadBackup = { Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("No default model").performClick()
        compose.onNodeWithText("Add provider").assertDoesNotExist()
        pressBack()
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("Native").performClick()
        compose.onNodeWithText("Sign in with an API key").performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Sign in with an API key").assertIsSelected()
        pressBack()
        compose.onNodeWithContentDescription("Search providers").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Native").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Connection").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Choose a model").assertIsDisplayed()
    }

    @Test
    fun restoringInterruptedAuthenticationDoesNotRestartTheLogin() {
        val restoration = StateRestorationTester(compose)
        val service = TestComponents()
        var logins = 0
        restoration.setContent {
            App(components = service, onSend = {}, loadProviders = { Result.Success(catalog) },
                loginProvider = { _, _ ->
                    logins++
                    awaitCancellation()
                },
                initialDestination = Destination.Settings(SettingsDestination.Providers()))
        }
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("Native").performClick()
        compose.onNodeWithText("Connect").performClick()
        compose.onNodeWithTag("loading-layer").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, logins) }
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Sign-in was interrupted. Go back and try again.").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, logins) }
        pressBack()
        compose.onNodeWithText("Connect").assertIsDisplayed()
    }

    @Test
    fun removingTheSetupProviderDismissesOnlyItsSetupEntry() {
        val method = ProviderMethod("api_key", "Environment", "Use the environment", false)
        val provider = ModelProvider("native", "Native", true, listOf(method), null)
        val service = TestComponents()
        compose.setContent {
            App(
                components = service, onSend = {},
                loadProviders = loadProviders@{ Result.Success(ProviderCatalog(providers = listOf(provider))) },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Native").performClick()
        compose.onNodeWithText("Native setup").assertIsDisplayed()
        compose.runOnIdle { service.publishCatalog(ProviderCatalog()) }
        compose.onNodeWithText("This provider setup is no longer available.").assertIsDisplayed()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Native setup").assertDoesNotExist()
        compose.onNodeWithText("Add provider").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Connection").assertIsDisplayed()
    }
}
