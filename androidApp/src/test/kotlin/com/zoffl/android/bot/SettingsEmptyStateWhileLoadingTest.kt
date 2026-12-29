package com.zoffl.android.bot

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderMethod
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.zoffl.android.bot.TestApp as App

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class SettingsEmptyStateWhileLoadingTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test
    fun defaultModelDoesNotShowEmptyStateWhileRefreshing() {
        val model = AvailableModel("fixture", "first", "First model")
        val initial = ProviderCatalog()
        val refreshGate = CompletableDeferred<ProviderCatalog>()
        val current = MutableStateFlow(initial)
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(providers = fixtureProvider(initial))),
                onSend = {},
                loadProviders = { Result.Success(current.value) },
                queryProviders = { Result.Success(current.value) },
                refreshProviders = {
                    val refreshed = refreshGate.await()
                    current.value = refreshed
                    Result.Success(refreshed)
                },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("No default model").performClick()

        compose.onNodeWithTag("content-reload-progress").assertIsDisplayed()
        compose.onNodeWithText("No models found").assertDoesNotExist()

        compose.runOnIdle { refreshGate.complete(ProviderCatalog(models = listOf(model), displayModels = listOf(model))) }
        compose.onNodeWithText("First model").assertIsDisplayed()
        compose.onNodeWithText("No models found").assertDoesNotExist()
    }

    @Test
    fun defaultModelShowsEmptyStateAfterRefreshCompletesEmpty() {
        val initial = ProviderCatalog()
        val refreshGate = CompletableDeferred<ProviderCatalog>()
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(providers = fixtureProvider(initial))),
                onSend = {},
                loadProviders = { Result.Success(initial) },
                queryProviders = { Result.Success(initial) },
                refreshProviders = { Result.Success(refreshGate.await()) },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("No default model").performClick()

        compose.onNodeWithText("No models found").assertDoesNotExist()

        compose.runOnIdle { refreshGate.complete(initial) }
        compose.onNodeWithText("No models found").assertIsDisplayed()
    }

    @Test
    fun providersScreenDoesNotShowEmptyStateWhileRefreshing() {
        val catalog = mutableStateOf(ProviderCatalog(refreshing = true))
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(providers = fixtureProvider(catalog.value))),
                onSend = {},
                loadProviders = { Result.Success(catalog.value) },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Providers and models").performClick()

        compose.onNodeWithText("No configured providers").assertDoesNotExist()

        compose.runOnIdle { catalog.value = catalog.value.copy(refreshing = false) }
        compose.onNodeWithText("No configured providers").assertIsDisplayed()
    }

    @Test
    fun providerSelectionDoesNotShowEmptyStateWhileRefreshing() {
        val provider = ModelProvider("fixture", "Fixture provider", false, listOf(ProviderMethod("api_key", "API key", "", true)), null)
        val catalog = mutableStateOf(ProviderCatalog())
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(providers = fixtureProvider(catalog.value))),
                onSend = {},
                loadProviders = { Result.Success(catalog.value) },
                queryProviders = { Result.Success(catalog.value) },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").performClick()
        compose.onNodeWithContentDescription("Search providers").assertIsDisplayed()

        compose.runOnIdle { catalog.value = catalog.value.copy(refreshing = true) }
        compose.onNodeWithTag("content-reload-progress").assertIsDisplayed()
        compose.onNodeWithText("No matching providers").assertDoesNotExist()

        compose.runOnIdle {
            catalog.value = ProviderCatalog(
                providers = listOf(provider),
                providerMatches = emptyList(),
                refreshing = false,
            )
        }
        compose.onNodeWithText("No matching providers").assertIsDisplayed()
    }
}
