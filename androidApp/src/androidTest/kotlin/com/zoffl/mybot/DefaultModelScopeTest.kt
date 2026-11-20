package com.zoffl.mybot

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import com.zoffl.mybot.TestApp as App

class DefaultModelScopeTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun changingModelScopeAndRetryingAQueryPreservesTheSelectedDefault() {
        val first = AvailableModel("fixture", "selected", "Selected model")
        val second = AvailableModel("fixture", "outside-scope", "Outside scope model")
        val catalog = ProviderCatalog(
            providers = listOf(ModelProvider("fixture", "Fixture provider", true, emptyList(), null)),
            models = listOf(first), displayModels = listOf(first, second), defaultModel = first.ref,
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
        compose.onNode(hasText("Default model") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithText("Selected model").assertIsSelected()
        compose.onNodeWithText("Outside scope model").assertDoesNotExist()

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
        compose.runOnIdle { failAll = false }
        compose.onNodeWithText("Retry").performClick()
        compose.onNodeWithText("Scope catalogue unavailable").assertDoesNotExist()
        compose.onNodeWithText("Outside scope model").assertIsDisplayed()
        compose.onNodeWithText("Selected model").assertIsSelected()
        compose.runOnIdle { assertEquals("all", queries.last().scope); assertEquals(0, selections) }
    }
}
