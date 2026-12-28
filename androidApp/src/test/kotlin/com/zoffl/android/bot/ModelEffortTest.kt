package com.zoffl.android.bot

import android.app.Application
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.test.espresso.Espresso.pressBack
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.gateway.settings.ModelEffort
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderSessionState
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.ui.Destination
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.providers.ProvidersScreen
import com.zoffl.android.bot.ui.settings.providers.ProvidersViewModel
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class ModelEffortTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    private val first = AvailableModel("fixture", "first", "First model")
    private val second = AvailableModel("fixture", "second", "Second model")

    @Test fun selectingEffortKeepsProvidersVisibleWithoutReloadingModels() {
        var catalog = catalog(ModelEffort(modelRefOf(first), listOf("low", "medium", "high"), "low"))
        val source = MutableStateFlow<ProviderState>(Readiness.Ready(ProviderSessionState(catalog, first)))
        val finishSave = CompletableDeferred<Unit>()
        val session = mockk<ProviderModelsClient> {
            every { state } returns source
            coEvery { load() } returns Result.Success(Unit)
            coEvery { setModelEffort(modelRefOf(first), "high") } coAnswers {
                finishSave.await()
                catalog = catalog.copy(modelEffort = ModelEffort(modelRefOf(first), listOf("low", "medium", "high"), "high"))
                source.value = Readiness.Ready(ProviderSessionState(catalog, first))
                Result.Success(Unit)
            }
        }
        val model = ProvidersViewModel(session)
        compose.setContent {
            MaterialTheme { ProvidersScreen({ error("Effort must not open the default model picker") }, {}, model) }
        }
        compose.onNodeWithText("Effort").performTouchInput { click() }
        dialogText("High").performClick()
        try {
            capture("effort-saving.png")
            compose.onNode(isDialog()).assertDoesNotExist()
            compose.onNodeWithText("Effort").assertIsDisplayed().assertIsNotEnabled()
            compose.onNodeWithText("Effort").performTouchInput { click() }
            compose.onNode(isDialog()).assertDoesNotExist()
            compose.onNodeWithTag("loading-layer").assertDoesNotExist()
            compose.onNodeWithText("First model").assertIsDisplayed()
            compose.onNodeWithText("Add provider").assertIsDisplayed()
        } finally {
            compose.runOnIdle { finishSave.complete(Unit) }
        }
        compose.onNodeWithText("High").assertIsDisplayed()
        compose.onNodeWithTag("loading-layer").assertDoesNotExist()
        coVerify(exactly = 1) { session.load() }
        coVerify(exactly = 0) { session.query(any()) }
    }

    @Test fun supportedEffortAppearsBelowDefaultModelAndPersistsAfterResume() {
        var catalog = catalog(ModelEffort(modelRefOf(first), listOf("low", "medium", "high"), "low"))
        val source = MutableStateFlow<ProviderState>(Readiness.Ready(ProviderSessionState(catalog, first)))
        val session = mockk<ProviderModelsClient> {
            every { state } returns source
            coEvery { load() } returns Result.Success(Unit)
            coEvery { setModelEffort(modelRefOf(first), "high") } coAnswers {
                catalog = catalog.copy(modelEffort = ModelEffort(modelRefOf(first), listOf("low", "medium", "high"), "high"))
                source.value = Readiness.Ready(ProviderSessionState(catalog, first))
                Result.Success(Unit)
            }
        }
        val model = ProvidersViewModel(session)
        compose.setContent { MaterialTheme { ProvidersScreen({}, {}, model) } }
        compose.onAllNodesWithText("Effort").assertCountEquals(1)
        val selected = compose.onNodeWithText("First model", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val effort = compose.onNodeWithText("Effort").fetchSemanticsNode().boundsInRoot
        assertTrue(effort.top > selected.bottom)
        compose.onNodeWithText("Effort").performClick()
        dialogText("Effort").assertIsDisplayed()
        dialogText("Low").assertIsDisplayed().assertIsSelected()
        dialogText("Medium").assertIsDisplayed().assertIsNotSelected()
        dialogText("High").assertIsDisplayed().assertIsNotSelected()
        compose.onNodeWithText("Off").assertDoesNotExist()
        compose.onNodeWithText("Max").assertDoesNotExist()
        capture("effort-options.png")
        dialogText("Cancel").performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("Low").assertIsDisplayed()
        coVerify(exactly = 0) { session.setModelEffort(any(), any()) }
        compose.onNodeWithText("Effort").performClick()
        dialogText("High").performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("High").assertIsDisplayed()
        coVerify(exactly = 1) { session.setModelEffort(modelRefOf(first), "high") }
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText("High").assertIsDisplayed()
        compose.onNodeWithText("First model").assertIsDisplayed()
        coVerify(exactly = 1) { session.load() }
        coVerify(exactly = 0) { session.query(any()) }
        capture("effort-saved.png")
    }

    @Test fun changingModelReplacesSupportedOptionsAndRestoresItsSavedEffort() {
        val firstEffort = ModelEffort(modelRefOf(first), listOf("off", "low", "medium", "high", "max"), "max")
        val secondEffort = ModelEffort(modelRefOf(second), listOf("low", "medium", "high"), "high")
        var catalog = catalog(firstEffort)
        val saved = mutableListOf<ModelRef>()
        compose.setContent {
            TestApp(components = rememberComponents(TestComponentState()), onSend = {},
                loadProviders = { Result.Success(catalog) },
                setDefaultModel = { selection ->
                    saved.add(selection)
                    val effort = if (selection == modelRefOf(first)) firstEffort else secondEffort
                    catalog = catalog.copy(defaultModel = selection, modelEffort = effort)
                    Result.Success(catalog)
                },
                initialDestination = Destination.Settings(SettingsDestination.Providers()))
        }
        compose.onNodeWithText("Max").assertIsDisplayed()
        compose.onNodeWithText("Default model").performTouchInput { click() }
        compose.onNodeWithText("Effort").assertIsDisplayed()
        compose.onNodeWithText("First model").performTouchInput { click() }
        compose.onNodeWithText("Effort").assertDoesNotExist()
        compose.onNodeWithText("Second model").performClick()
        compose.onNodeWithText("Second model").assertIsSelected()
        pressBack()
        compose.onAllNodesWithText("Effort").assertCountEquals(1)
        compose.onNodeWithText("High").assertIsDisplayed()
        compose.onNodeWithText("Effort").performClick()
        dialogText("Low").assertIsDisplayed()
        dialogText("Medium").assertIsDisplayed()
        dialogText("High").assertIsSelected()
        compose.onNodeWithText("Max").assertDoesNotExist()
        compose.onNodeWithText("Off").assertDoesNotExist()
        capture("effort-trimmed.png")
        pressBack()
        compose.onNodeWithText("Second model").performClick()
        compose.onNodeWithText("First model").performClick()
        compose.onNodeWithText("First model").assertIsSelected()
        pressBack()
        compose.onNodeWithText("Max").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(modelRefOf(second), modelRefOf(first)), saved) }
    }

    private fun dialogText(text: String) = compose.onNode(hasText(text) and hasAnyAncestor(isDialog()))

    private fun catalog(effort: ModelEffort) = ProviderCatalog(
        providers = listOf(ModelProvider("fixture", "Fixture", true, emptyList(), null)),
        models = listOf(first, second), defaultModel = modelRefOf(first), modelEffort = effort,
    )

    private fun capture(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (InstrumentationRegistry.getArguments().getString("capture-model-effort") != "true") return
        compose.waitForIdle()
        val output = File(instrumentation.targetContext.getExternalFilesDir(null), name)
        val screenshot = instrumentation.uiAutomation.takeScreenshot()
        try {
            output.outputStream().use { assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            screenshot.recycle()
        }
    }
}
