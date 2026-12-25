package com.zoffl.android.bot

import android.graphics.Bitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderMethod
import java.io.File
import org.junit.Assert.assertTrue

fun settingsProviderMethod(id: String, name: String) = ProviderMethod(id, name, "", true)

fun settingsProvider(id: String, name: String, configured: Boolean, methods: List<ProviderMethod>) =
    ModelProvider(id, name, configured, methods, if (configured) "API key configured" else "Not configured")

fun ComposeContentTestRule.captureDialog(name: String) {
    waitForIdle()
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.uiAutomation.waitForIdle(500, 5_000)
    val screenshot = instrumentation.uiAutomation.takeScreenshot()
    File(instrumentation.targetContext.cacheDir, name).outputStream().use {
        screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)
    }
    screenshot.recycle()
}

fun ComposeContentTestRule.openSettings() {
    if (onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()) {
        onNodeWithContentDescription("Back").performClick()
    }
    onNodeWithContentDescription("Settings").performClick()
    waitForIdle()
}

fun ComposeContentTestRule.openBackupField(label: String): SemanticsNodeInteraction {
    onNodeWithText(label).performScrollTo().performClick()
    return onNode(hasSetTextAction())
}

fun ComposeContentTestRule.openDefaultModel(modelLabel: String) {
    onNodeWithText(modelLabel).performScrollTo().performClick()
    onNodeWithContentDescription("Search models").assertIsDisplayed()
    onNode(isDialog()).assertDoesNotExist()
}

fun ComposeContentTestRule.editBackupField(label: String, value: String) {
    val field = openBackupField(label)
    if (label == "Backup password") {
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.Password, Unit))
    }
    field.performTextReplacement(value)
    closeSoftKeyboard()
    onNodeWithText("OK").performClick()
}

fun ComposeContentTestRule.assertBackupField(label: String, value: String) {
    val field = openBackupField(label)
    field.assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString(value)))
    if (label == "Backup password") {
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.Password, Unit))
    }
    onNode(hasText("Cancel") and hasAnyAncestor(isDialog()))
        .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
    onNode(isDialog()).assertDoesNotExist()
}
