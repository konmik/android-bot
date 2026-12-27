package com.zoffl.android.bot

import android.app.Application
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import com.zoffl.android.bot.TestApp as App

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class DefaultModelScopeTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test
    fun scopeChangesLoadModelsAndResumeKeepsTheFailedScope() {
        val first = AvailableModel("fixture", "selected", "Selected model")
        val second = AvailableModel("fixture", "outside-scope", "Outside scope model")
        val catalog = ProviderCatalog(
            providers = listOf(ModelProvider("fixture", "Fixture provider", true, emptyList(), null)),
            models = listOf(first), displayModels = listOf(first, second), defaultModel = modelRefOf(first),
            scope = "scoped", hasScopes = true,
        )
        val queries = mutableListOf<ProviderQuery>()
        val allowAllModels = CompletableDeferred<Unit>()
        var failAll = false
        var selections = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(providers = fixtureProvider(catalog))),
                onSend = {},
                loadProviders = { Result.Success(catalog) },
                queryProviders = { query ->
                    queries += query
                    if (query.scope == "all") allowAllModels.await()
                    if (failAll && query.scope == "all") Result.Failure("Scope catalogue unavailable")
                    else Result.Success(catalog.copy(scope = query.scope ?: "scoped",
                        models = if (query.scope == "all") listOf(first, second) else listOf(first)))
                },
                setDefaultModel = { selected ->
                    selections++
                    Result.Success(catalog.copy(defaultModel = selected))
                },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText(first.name).performScrollTo().performClick()
        compose.onNodeWithText("Selected model").assertIsSelected()
        compose.onNodeWithText("Outside scope model").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(ProviderQuery()), queries) }

        compose.onNodeWithText("All models").performClick()
        compose.onNodeWithTag("content-reload-progress").assertIsDisplayed()
        compose.onNodeWithTag("loading-layer").assertDoesNotExist()
        compose.onNodeWithContentDescription("Search models").assertIsEnabled()
        compose.onNodeWithText("Selected model").assertIsDisplayed().assertIsSelected()
        compose.onNodeWithText("Outside scope model").assertDoesNotExist()
        compose.runOnIdle { allowAllModels.complete(Unit) }
        compose.onNodeWithText("Outside scope model").assertIsDisplayed()
        compose.onNodeWithText("Selected model").assertIsSelected()
        compose.onNodeWithTag("content-reload-progress").assertDoesNotExist()
        compose.runOnIdle { assertEquals("all", queries.last().scope); assertEquals(0, selections) }

        compose.onNodeWithText("Scoped models").performClick()
        compose.onNodeWithText("Outside scope model").assertDoesNotExist()
        compose.runOnIdle { assertEquals("scoped", queries.last().scope); failAll = true }
        compose.onNodeWithText("All models").performClick()
        compose.onNodeWithText("Scope catalogue unavailable").assertIsDisplayed()
        compose.onNodeWithText("Selected model").assertIsSelected()
        val failedQueries = compose.runOnIdle { failAll = false; queries.toList() }
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithText("All models").performClick()
        compose.onNodeWithText("Scope catalogue unavailable").assertIsDisplayed()
        compose.runOnIdle { assertEquals(failedQueries, queries) }

        compose.onNodeWithText("Scoped models").performClick()
        compose.onNodeWithText("All models").performClick()
        compose.onNodeWithText("Scope catalogue unavailable").assertDoesNotExist()
        compose.onNodeWithText("Outside scope model").assertIsDisplayed()
        compose.onNodeWithText("Selected model").assertIsSelected()
        compose.runOnIdle { assertEquals("all", queries.last().scope); assertEquals(0, selections) }
    }
}
