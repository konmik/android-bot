package com.zoffl.mybot

import androidx.activity.compose.BackHandler
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.espresso.Espresso.pressBack
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.ui.PiApp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SettingsTest {
    @get:Rule
    val compose = createComposeRule()

    private fun openSettings() {
        compose.onNodeWithText("Menu").performClick()
        compose.onNodeWithText("Settings").performClick()
        compose.waitForIdle()
    }

    @Test
    fun cancelAndBackPreservePromptAndDiscardKeyChanges() {
        compose.setContent {
            PiApp(ChatState(phase = ChatPhase.Ready), {}, { "saved-key" }, {},
                backHandler = { enabled, onBack -> BackHandler(enabled, onBack) })
        }
        compose.onNode(hasSetTextAction()).performTextInput("Unsent prompt")
        openSettings()
        compose.onNode(hasSetTextAction()).performTextReplacement("discarded-key")
        compose.onNodeWithText("Cancel").performClick()
        compose.onNode(hasSetTextAction()).assertTextEquals("Unsent prompt")
        openSettings()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("saved-key")))
        pressBack()
        compose.onNode(hasSetTextAction()).assertTextEquals("Unsent prompt")
        compose.onNodeWithText("Menu").performClick()
        pressBack()
        compose.onNode(hasSetTextAction()).assertTextEquals("Unsent prompt")
    }

    @Test
    fun keyIsMaskedValidatedSavedAndLoadedAgain() {
        var saved = ""
        compose.setContent {
            PiApp(ChatState(phase = ChatPhase.Ready), {}, { saved }, { saved = it })
        }
        openSettings()
        val editor = compose.onNode(hasSetTextAction())
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.Password, Unit))
        for (invalid in listOf("", "has space", "!command", "\$ENV")) {
            editor.performTextReplacement(invalid)
            compose.onNodeWithText("Save").performClick()
            compose.onNodeWithText("Enter a valid DeepSeek API key.").assertExists()
            compose.runOnIdle { assertEquals("", saved) }
        }
        editor.performTextReplacement("  new-key  ")
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("API key saved.").assertExists()
        compose.runOnIdle { assertEquals("new-key", saved) }
        openSettings()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("new-key")))
    }

    @Test
    fun saveFailureKeepsTheDraftAndShowsSafeError() {
        compose.setContent {
            PiApp(ChatState(phase = ChatPhase.Ready), {}, { "" }, { error("secret-key") })
        }
        openSettings()
        compose.onNode(hasSetTextAction()).performTextInput("new-key")
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Could not save the API key. Try again.").assertExists()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("new-key")))
    }
}
