package com.zoffl.mybot

import com.zoffl.mybot.util.Result

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isRoot
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderMethod
import com.zoffl.mybot.TestApp as App
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.settings.SettingsDestination
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

class SettingsNavigationTest {
    @get:Rule val compose = createComposeRule()

    private val catalog = ProviderCatalog(providers = listOf(
        ModelProvider("native", "Native", true, listOf(ProviderMethod("oauth", "Account", "", true)), null),
    ), providerMatches = listOf("native"))

    @Test
    fun defaultBackCanLeaveWhileBackupSettingsAreLoading() {
        val loaded = CompletableDeferred<BackupConnection>()
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {}, loadProviders = { Result.Success(catalog) }, loadBackup = { Result.Success(loaded.await()) },
            )
        }
        try {
            compose.onNodeWithContentDescription("Settings").performClick()
            compose.onNodeWithContentDescription("Back").assertIsEnabled()
            pressBack()
            compose.onNodeWithText("Choose a model to start chatting").assertIsDisplayed()
            compose.runOnIdle { assertFalse(loaded.isCompleted) }
        } finally { loaded.cancel() }
    }

    @Test
    fun libraryRestorationKeepsTheVisitedPagesAndDefaultBackPath() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {}, loadProviders = { Result.Success(catalog) }, loadBackup = { Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Default model").performClick()
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("Sign in with an account").performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithContentDescription("Search providers").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Select authentication method:").assertIsDisplayed()
        onView(isRoot()).inRoot(isDialog()).perform(ViewActions.pressBack())
        compose.onNodeWithContentDescription("Search models").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Native").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Connection").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Choose a model to start chatting").assertIsDisplayed()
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
        compose.onNodeWithText("Sign in with an account").performClick()
        compose.onNodeWithText("Native").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithTag("loading-layer").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, logins) }
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Sign-in was interrupted. Go back and try again.").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, logins) }
        pressBack()
        compose.onNodeWithContentDescription("Search providers").assertIsDisplayed()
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
