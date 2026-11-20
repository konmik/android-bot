package com.zoffl.mybot

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelEffort
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderSessionState
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelScreen
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ModelEffortTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val first = AvailableModel("fixture", "first", "First model")
    private val second = AvailableModel("fixture", "second", "Second model")

    @Test fun selectingEffortKeepsTheScreenVisibleWithoutReloadingModels() {
        var catalog = catalog(ModelEffort(first.ref, listOf("low", "medium", "high"), "low"))
        val source = MutableStateFlow<ProviderState>(Readiness.Ready(ProviderSessionState(catalog, first)))
        val finishSave = CompletableDeferred<Unit>()
        val session = mockk<ProviderModelsClient> {
            every { state } returns source
            coEvery { query(any()) } coAnswers { Result.Success(catalog) }
            coEvery { setModelEffort(first.ref, "high") } coAnswers {
                finishSave.await()
                catalog = catalog.copy(modelEffort = ModelEffort(first.ref, listOf("low", "medium", "high"), "high"))
                source.value = Readiness.Ready(ProviderSessionState(catalog, first))
                Result.Success(Unit)
            }
        }
        val model = DefaultModelViewModel(session)
        compose.setContent { MaterialTheme { DefaultModelScreen(model = model) } }
        compose.onNodeWithText("Effort").performClick()
        compose.onNodeWithText("High").performClick()
        try {
            capture("effort-saving.png")
            compose.onNodeWithText("Effort").assertIsEnabled()
            compose.onNodeWithTag("loading-layer").assertDoesNotExist()
            compose.onNodeWithText("First model").assertIsDisplayed()
        } finally {
            compose.runOnIdle { finishSave.complete(Unit) }
        }
        compose.onNodeWithText("High").assertIsDisplayed()
        compose.onNodeWithTag("loading-layer").assertDoesNotExist()
        coVerify(exactly = 1) { assertNotNull(session.query(any())) }
    }

    @Test fun supportedEffortAppearsBelowSelectedModelAndPersistsAfterResume() {
        var catalog = catalog(ModelEffort(first.ref, listOf("low", "medium", "high"), "low"))
        val source = MutableStateFlow<ProviderState>(Readiness.Ready(ProviderSessionState(catalog, first)))
        val session = mockk<ProviderModelsClient> {
            every { state } returns source
            coEvery { query(any()) } coAnswers { Result.Success(catalog) }
            coEvery { setModelEffort(first.ref, "high") } coAnswers {
                catalog = catalog.copy(modelEffort = ModelEffort(first.ref, listOf("low", "medium", "high"), "high"))
                source.value = Readiness.Ready(ProviderSessionState(catalog, first))
                Result.Success(Unit)
            }
        }
        val model = DefaultModelViewModel(session)
        compose.setContent { MaterialTheme { DefaultModelScreen(model = model) } }
        compose.onAllNodesWithText("Effort").assertCountEquals(1)
        val selected = compose.onNodeWithText("First model").fetchSemanticsNode().boundsInRoot
        val effort = compose.onNodeWithText("Effort").fetchSemanticsNode().boundsInRoot
        assertTrue(effort.top > selected.bottom)
        compose.onNodeWithText("Effort").performClick()
        compose.onNodeWithText("Medium").assertIsDisplayed()
        compose.onNodeWithText("High").assertIsDisplayed()
        compose.onNodeWithText("Off").assertDoesNotExist()
        compose.onNodeWithText("Max").assertDoesNotExist()
        capture("effort-options.png")
        compose.onNodeWithText("High").performClick()
        compose.onNodeWithText("High").assertIsDisplayed()
        coVerify(exactly = 1) { assertNotNull(session.setModelEffort(first.ref, "high")) }
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText("High").assertIsDisplayed()
        compose.onNodeWithText("First model").assertIsSelected()
        coVerify(exactly = 1) { assertNotNull(session.query(any())) }
        capture("effort-saved.png")
    }

    @Test fun changingModelReplacesSupportedOptionsAndRestoresItsSavedEffort() {
        val firstEffort = ModelEffort(first.ref, listOf("off", "low", "medium", "high", "max"), "max")
        val secondEffort = ModelEffort(second.ref, listOf("low", "medium", "high"), "high")
        var catalog = catalog(firstEffort)
        val source = MutableStateFlow<ProviderState>(Readiness.Ready(ProviderSessionState(catalog, first)))
        val session = mockk<ProviderModelsClient> {
            every { state } returns source
            coEvery { query(any()) } coAnswers { Result.Success(catalog) }
            coEvery { setDefault(second.ref) } coAnswers {
                catalog = catalog.copy(defaultModel = second.ref, modelEffort = secondEffort)
                source.value = Readiness.Ready(ProviderSessionState(catalog, second))
                Result.Success(Unit)
            }
            coEvery { setDefault(first.ref) } coAnswers {
                catalog = catalog.copy(defaultModel = first.ref, modelEffort = firstEffort)
                source.value = Readiness.Ready(ProviderSessionState(catalog, first))
                Result.Success(Unit)
            }
        }
        val model = DefaultModelViewModel(session)
        compose.setContent { MaterialTheme { DefaultModelScreen(model = model) } }
        compose.onNodeWithText("Max").assertIsDisplayed()
        compose.onNodeWithText("Second model").performClick()
        compose.onNodeWithText("Second model").assertIsSelected()
        compose.onAllNodesWithText("Effort").assertCountEquals(1)
        compose.onNodeWithText("High").assertIsDisplayed()
        compose.onNodeWithText("Effort").performClick()
        compose.onNodeWithText("Low").assertIsDisplayed()
        compose.onNodeWithText("Medium").assertIsDisplayed()
        compose.onNodeWithText("Max").assertDoesNotExist()
        compose.onNodeWithText("Off").assertDoesNotExist()
        capture("effort-trimmed.png")
        compose.onNodeWithText("Effort").performClick()
        compose.onNodeWithText("First model").performClick()
        compose.onNodeWithText("First model").assertIsSelected()
        compose.onNodeWithText("Max").assertIsDisplayed()
        coVerify(exactly = 1) { assertNotNull(session.setDefault(second.ref)) }
        coVerify(exactly = 1) { assertNotNull(session.setDefault(first.ref)) }
    }

    private fun catalog(effort: ModelEffort) = ProviderCatalog(
        providers = listOf(ModelProvider("fixture", "Fixture", true, emptyList(), null)),
        models = listOf(first, second), defaultModel = first.ref, modelEffort = effort,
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
