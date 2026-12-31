package com.zoffl.android.bot

import android.app.Application
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.RuleChain
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.search.SearchPreferences

import com.zoffl.android.bot.util.Result

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.TestApp as App
import kotlinx.coroutines.CompletableDeferred
import androidx.test.espresso.Espresso.pressBack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class ModelSetupTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test
    fun modelSetupCardBackReturnsToMainScreen() {
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), providers = fixtureProvider(ProviderCatalog()), device = fixtureDevice(true), credentialStatus = storedScreenCredential())),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(ProviderCatalog()) },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithText("Set up model").performClick()
        compose.onNodeWithText("Providers and models").assertIsDisplayed()
        val providersBounds = compose.onNodeWithText("Providers").fetchSemanticsNode().boundsInRoot
        val addProviderBounds = compose.onNodeWithText("Add provider").fetchSemanticsNode().boundsInRoot
        val defaultModelBounds = compose.onNodeWithText("Default model").fetchSemanticsNode().boundsInRoot
        val noDefaultBounds = compose.onNodeWithText("No default model").fetchSemanticsNode().boundsInRoot
        assertTrue(providersBounds.bottom <= defaultModelBounds.top)
        assertTrue(addProviderBounds.bottom <= defaultModelBounds.top)
        assertTrue(defaultModelBounds.bottom <= noDefaultBounds.top)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Choose a model").assertIsDisplayed()
        compose.onNodeWithText("Set up model").performClick()
        compose.onNodeWithText("Providers and models").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Choose a model").assertIsDisplayed()
    }

    @Test
    fun chatRequiresAnAvailableDefaultFromItsAuthenticatedProvider() {
        val ready = authenticatedModelCatalog()
        val provider = ready.providers.single()
        val blocked = listOf(
            ProviderCatalog(),
            ready.copy(defaultModel = null),
            ready.copy(providers = listOf(provider.copy(configured = false))),
            ready.copy(providers = listOf(provider.copy(id = "another-provider"))),
            ready.copy(defaultModel = ModelRef(provider.id, "unavailable-model")),
        )
        var catalog by mutableStateOf(blocked.first())
        var selections = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), providers = fixtureProvider(catalog), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), projects = ProjectsState(listOf(Project("Existing project", "existing"))))),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
                onSelectProject = onSelectProject@{
                    selections++
                    Result.Success(Unit)
                },
            )
        }
        for (candidate in blocked) {
            compose.runOnIdle { catalog = candidate }
            compose.onNodeWithText("Choose a model").assertIsDisplayed()
            compose.onNodeWithText("Set up model").assertIsDisplayed()
            compose.onNodeWithText("Open chat").assertDoesNotExist()
            compose.onNodeWithText("Existing project").assertDoesNotExist()
            compose.onNodeWithContentDescription("New project").assertDoesNotExist()
        }
        compose.runOnIdle { assertEquals(0, selections) }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Chat").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, selections) }
    }

    @Test
    fun modelSearchDoesNotBlockAnAuthenticatedDefault() {
        val ready = authenticatedModelCatalog()
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(ready.copy(models = emptyList())))),
                onSend = {},
                onSelectProject = onSelectProject@{

                    Result.Success(Unit)
                },
            )
        }
        compose.onNodeWithText("Choose a model").assertDoesNotExist()
        compose.onNodeWithText("Open chat").assertIsDisplayed().performClick()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
    }

    @Test
    fun setupCardOpensProvidersAndSelectingDefaultUnlocksTheFirstChat() {
        val ready = authenticatedModelCatalog()
        val catalog = ready.copy(defaultModel = null)
        var accepted = catalog
        var selections = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(catalog))),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(accepted) },
                setDefaultModel = setDefaultModel@{ model ->
                    Result.Success(run {
                        assertEquals(ready.defaultModel, model)
                        accepted = ready
                        ready
                    })
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
                onSelectProject = onSelectProject@{
                    selections++
                    Result.Success(Unit)
                },
            )
        }
        compose.onNodeWithText("Set up model").performClick()
        compose.onNodeWithText("No default model").assertIsDisplayed()
        compose.onNodeWithText("Add provider").assertIsDisplayed()
        compose.onNodeWithText("No default model").performClick()
        compose.onNodeWithText("Test model").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Test model").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Choose a model").assertDoesNotExist()
        compose.onNodeWithText("Open chat").assertIsDisplayed().performClick()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, selections) }
    }

    @Test
    fun firstSettingsVisitDisplaysTheDefaultAlreadyPublishedInSharedState() {
        val initial = authenticatedModelCatalog()
        val updatedModel = AvailableModel("updated-provider", "updated-model", "Updated model")
        val updated = ProviderCatalog(
            providers = listOf(initial.providers.single().copy(id = updatedModel.provider, name = "Updated provider")),
            models = listOf(updatedModel),
            defaultModel = modelRefOf(updatedModel),
        )
        var published by mutableStateOf<ProviderCatalog?>(initial)
        var backend = initial
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(published))),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(backend.also { published = it }) },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.runOnIdle { published = updated }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Updated model").assertIsDisplayed()
        compose.onAllNodesWithText("Updated provider")[0].assertIsDisplayed()
        compose.onNodeWithText("Test model").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithText("Choose a model").assertDoesNotExist()
    }

    @Test
    fun repeatedProviderVisitsShareTheSingleStartupLoad() {
        val initial = authenticatedModelCatalog()
        val startup = CompletableDeferred<ProviderCatalog>()
        var loads = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = storedScreenCredential())),
                onSend = {},
                loadProviders = { loads++; Result.Success(startup.await()) },
                loadBackup = { Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithTag("loading-layer").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithTag("loading-layer").assertIsDisplayed()
        compose.runOnIdle { startup.complete(initial) }
        compose.onNodeWithText("Test model").assertIsDisplayed()
        repeat(3) {
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithText("Providers and models").performClick()
            compose.onNodeWithText("Test model").assertIsDisplayed()
            compose.onNodeWithTag("loading-layer").assertDoesNotExist()
        }
        compose.runOnIdle { assertEquals(1, loads) }
    }

    @Test
    fun lateStartupDataDoesNotReplaceNewerProviderState() {
        val startup = CompletableDeferred<ProviderCatalog>()
        var published by mutableStateOf<ProviderCatalog?>(null)
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(published))),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(startup.await()) },
            )
        }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.runOnIdle { published = authenticatedModelCatalog() }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.runOnIdle { startup.complete(ProviderCatalog()) }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithText("Choose a model").assertDoesNotExist()
    }

    @Test
    fun lateStartupDataDoesNotRestoreAnUnauthenticatedDefault() {
        val startup = CompletableDeferred<ProviderCatalog>()
        val ready = authenticatedModelCatalog()
        var published by mutableStateOf<ProviderCatalog?>(null)
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(published))),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(startup.await()) },
            )
        }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.runOnIdle {
            published = ready.copy(providers = ready.providers.map { it.copy(configured = false) })
        }
        compose.onNodeWithText("Choose a model").assertIsDisplayed()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
        compose.runOnIdle { startup.complete(ready) }
        compose.onNodeWithText("Choose a model").assertIsDisplayed()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
    }

    @Test
    fun lateStartupFailureDoesNotReplaceNewerProviderState() {
        val startup = CompletableDeferred<Result<ProviderCatalog, String>>()
        var published by mutableStateOf<ProviderCatalog?>(null)
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(published))),
                onSend = {},
                loadProviders = loadProviders@{ startup.await() },
            )
        }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.runOnIdle { published = authenticatedModelCatalog() }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.runOnIdle { startup.complete(Result.Failure("Startup load failed.")) }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithText("Startup load failed.").assertDoesNotExist()
    }

    @Test
    fun reopeningSettingsReadsTheRetainedSharedDefaultWithoutReloading() {
        val initial = authenticatedModelCatalog()
        val updatedModel = AvailableModel("updated-provider", "updated-model", "Updated model")
        val updated = ProviderCatalog(
            providers = listOf(initial.providers.single().copy(id = updatedModel.provider, name = "Updated provider")),
            models = listOf(updatedModel),
            defaultModel = modelRefOf(updatedModel),
        )
        var published by mutableStateOf<ProviderCatalog?>(initial)
        var loads = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(published))),
                onSend = {},
                loadProviders = { loads++; error("Display-only provider visits must not load") },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Test model").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithText("Choose a model").assertDoesNotExist()
        compose.runOnIdle { published = updated }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Updated model").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, loads) }
        compose.onNodeWithText("Test model").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithText("Choose a model").assertDoesNotExist()
    }

    @Test
    fun restoredChatKeepsTheAlreadyLoadedProviderReadiness() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(authenticatedModelCatalog()))),
                onSend = {},
                loadProviders = { error("A retained catalogue must not reload during restoration") },
            )
        }
        compose.onNodeWithText("Open chat").performClick()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
    }

    @Test
    fun restoredChatCannotBypassMissingAuthentication() {
        var catalog = authenticatedModelCatalog()
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(catalog))),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
            )
        }
        compose.onNodeWithText("Open chat").performClick()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        compose.runOnIdle {
            catalog = catalog.copy(providers = catalog.providers.map { it.copy(configured = false) })
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Choose a model").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
    }
}
