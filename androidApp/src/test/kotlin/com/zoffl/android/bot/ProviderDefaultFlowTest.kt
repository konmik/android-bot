package com.zoffl.android.bot

import android.app.Application
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.RuleChain
import java.io.FileInputStream
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.espresso.Espresso.pressBack
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderMethod
import com.zoffl.android.bot.ui.Destination
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.util.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class ProviderDefaultFlowTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    private val old = AvailableModel("old", "old-model", "Old model")
    private val added = AvailableModel("native", "new-model", "New model")
    private val account = ProviderMethod("oauth", "Account", "", true)

    @Test fun firstProviderIsCheckedAndLockedAndSelectedAfterAuthentication() {
        val provider = ModelProvider("native", "Native", false, listOf(account), null)
        val initial = ProviderCatalog(providers = listOf(provider) + listOf("Anthropic", "Amazon Bedrock", "Azure", "Cerebras", "DeepSeek", "Google", "OpenAI", "OpenRouter").map {
            ModelProvider(it.lowercase(), it, false, listOf(account.copy(status = "not configured")), null)
        })
        val authenticated = initial.copy(providers = listOf(provider.copy(configured = true)), models = listOf(added), displayModels = listOf(added))
        var logins = 0
        val saved = mutableListOf<ModelRef>()
        compose.setContent {
            TestApp(components = rememberComponents(TestComponentState()), onSend = {},
                loadProviders = { Result.Success(initial) },
                loginProvider = { _, _ -> logins++; Result.Success(authenticated) },
                setDefaultModel = { saved.add(it); Result.Success(authenticated.copy(defaultModel = it)) },
                initialDestination = Destination.Settings(SettingsDestination.Providers()))
        }
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("Select as default provider").assertDoesNotExist()
        capture("provider-catalogue.png")
        compose.onNodeWithText("Native").performClick()
        compose.onNodeWithText("Select as default provider").assertIsOn().assertIsNotEnabled()
        capture("provider-editor.png")
        compose.runOnIdle { assertEquals(0, logins) }
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("Connect").performClick()
        compose.onNodeWithText("Connected").assertIsDisplayed()
        compose.onNodeWithText("Select as default provider").assertIsOn().assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(1, logins)
            assertTrue(saved.isEmpty())
        }
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("New model").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(modelRefOf(added)), saved) }
    }

    @Test fun laterProviderStartsUncheckedAndOptInIsAppliedAfterAuthentication() {
        val provider = ModelProvider("native", "Native", false, listOf(account), null)
        val initial = ProviderCatalog(providers = listOf(
            ModelProvider("old", "Old", true, emptyList(), null), provider), models = listOf(old), defaultModel = modelRefOf(old))
        val authenticated = initial.copy(providers = initial.providers.map { it.copy(configured = true) },
            models = listOf(old, added), displayModels = listOf(old, added))
        val saved = mutableListOf<ModelRef>()
        compose.setContent {
            TestApp(components = rememberComponents(TestComponentState()), onSend = {},
                loadProviders = { Result.Success(initial) },
                loginProvider = { _, _ -> Result.Success(authenticated) },
                setDefaultModel = { saved.add(it); Result.Success(authenticated.copy(defaultModel = it)) },
                initialDestination = Destination.Settings(SettingsDestination.Providers()))
        }
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("Select as default provider").assertDoesNotExist()
        compose.onNodeWithText("Native").performClick()
        compose.onNodeWithText("Account").assertDoesNotExist()
        compose.onNodeWithText("Select as default provider").assertIsOff()
        compose.onNodeWithText("Connect").performClick()
        compose.onNodeWithText("Connected").assertIsDisplayed()
        compose.onNodeWithText("Select as default provider").assertIsOff().performClick().assertIsOn()
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("New model").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(modelRefOf(added)), saved) }
    }

    @Test fun noninteractiveProviderRequiresSaveAndCanRetrySelectionFailure() {
        val provider = ModelProvider("native", "Native", true,
            listOf(ProviderMethod("api_key", "Environment", "Use the environment", false, configured = true)), null)
        val initial = ProviderCatalog(providers = listOf(ModelProvider("old", "Old", true, emptyList(), null), provider),
            models = listOf(old, added), defaultModel = modelRefOf(old))
        val saved = mutableListOf<ModelRef>()
        val persisted = CompletableDeferred<Unit>()
        compose.setContent {
            TestApp(components = rememberComponents(TestComponentState()), onSend = {},
                loadProviders = { Result.Success(initial) },
                setDefaultModel = {
                    saved.add(it)
                    if (saved.size == 1) Result.Failure("Could not save default")
                    else { persisted.await(); Result.Success(initial.copy(defaultModel = it)) }
                },
                initialDestination = Destination.Settings(SettingsDestination.Providers()))
        }
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("Select as default provider").assertDoesNotExist()
        compose.onNodeWithText("Native").performClick()
        compose.onNodeWithText("Select as default provider").performClick()
        compose.onNodeWithText("Use the environment").assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertIsDisplayed()
        compose.runOnIdle { assertTrue(saved.isEmpty()) }
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Could not save default").assertIsDisplayed()
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Cancel").assertIsNotEnabled()
        pressBack()
        compose.onNodeWithText("Use the environment").assertIsDisplayed()
        compose.onRoot().performTouchInput { click(Offset(1f, centerY)) }
        compose.onNodeWithText("Use the environment").assertIsDisplayed()
        compose.runOnIdle { persisted.complete(Unit) }
        compose.onNodeWithText("New model").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(modelRefOf(added), modelRefOf(added)), saved) }
    }

    @Test fun firstProviderCannotLeaveWhileItsDefaultIsSaving() {
        val provider = ModelProvider("native", "Native", false, listOf(account), null)
        val initial = ProviderCatalog(providers = listOf(provider))
        val authenticated = initial.copy(providers = listOf(provider.copy(configured = true)), models = listOf(added), displayModels = listOf(added))
        val persisted = CompletableDeferred<Unit>()
        compose.setContent {
            TestApp(components = rememberComponents(TestComponentState()), onSend = {},
                loadProviders = { Result.Success(initial) },
                loginProvider = { _, _ -> Result.Success(authenticated) },
                setDefaultModel = { persisted.await(); Result.Success(authenticated.copy(defaultModel = it)) },
                initialDestination = Destination.Settings(SettingsDestination.Providers()))
        }
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("Native").performClick()
        compose.onNodeWithText("Connect").performClick()
        compose.onNodeWithText("Connected").assertIsDisplayed()
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithContentDescription("Back").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").assertIsNotEnabled()
        pressBack()
        compose.onNodeWithText("Select as default provider").assertIsDisplayed()
        compose.runOnIdle { persisted.complete(Unit) }
        compose.onNodeWithText("New model").assertIsDisplayed()
    }
    @Test fun editorCancelDiscardsTheConnectionAndDefaultChoice() {
        val provider = ModelProvider("native", "Native", false, listOf(account), null)
        val initial = ProviderCatalog(providers = listOf(ModelProvider("old", "Old", true, emptyList(), null), provider),
            models = listOf(old), defaultModel = modelRefOf(old))
        val authenticated = initial.copy(providers = listOf(initial.providers.first(), provider.copy(configured = true)),
            models = listOf(old, added), displayModels = listOf(old, added))
        var logins = 0
        val saved = mutableListOf<ModelRef>()
        compose.setContent {
            TestApp(components = rememberComponents(TestComponentState()), onSend = {},
                loadProviders = { Result.Success(initial) },
                loginProvider = { _, _ -> logins++; Result.Success(authenticated) },
                setDefaultModel = { saved.add(it); Result.Success(authenticated.copy(defaultModel = it)) },
                initialDestination = Destination.Settings(SettingsDestination.Providers()))
        }
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithText("Native").performClick()
        compose.onNodeWithText("Connect").performClick()
        compose.onNodeWithText("Connected").assertIsDisplayed()
        compose.onNodeWithText("Select as default provider").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Discard changes?").assertIsDisplayed()
        compose.onNodeWithText("Keep editing").performClick()
        compose.onNodeWithText("Select as default provider").assertIsOn()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Discard").performClick()
        compose.onNodeWithContentDescription("Search providers").assertIsDisplayed()
        compose.onNodeWithText("Native").performClick()
        compose.onNodeWithText("Connected").assertDoesNotExist()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("Select as default provider").assertIsOff()
        compose.runOnIdle {
            assertEquals(1, logins)
            assertTrue(saved.isEmpty())
        }
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("capture-provider-design") != "true") return
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(500, 5_000)
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("screencap -p /sdcard/Download/$name").use {
            FileInputStream(it.fileDescriptor).use { output -> output.readBytes() }
        }
    }

}
