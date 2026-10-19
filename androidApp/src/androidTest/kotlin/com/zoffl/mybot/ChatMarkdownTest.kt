package com.zoffl.mybot

import android.app.Activity
import android.app.Instrumentation.ActivityResult
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.espresso.intent.matcher.IntentMatchers.hasData
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.chat.ChatMessage
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.ui.chat.PiChatScreen
import org.hamcrest.Matchers.allOf
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileOutputStream

class ChatMarkdownTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun answersRenderMarkdownAndUpdateWhileStreaming() {
        val answer = mutableStateOf("# Heading\n\n**Strong** and *emphasis*\n\n- First\n- Second\n\n`inline`\n\n```kotlin\nval answer = 42\n```")
        compose.setContent {
            PiChatScreen(ChatState(phase = ChatPhase.Responding, messages = listOf(
                ChatMessage(ChatRole.User, "Keep **my input** literal"),
                ChatMessage(ChatRole.Assistant, answer.value),
            )), {})
        }
        waitForText("Heading")
        compose.onNodeWithText("Heading").assertIsDisplayed()
        compose.onNodeWithText("Keep **my input** literal").assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Strong and emphasis").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val text = layouts.single().layoutInput.text
        assertTrue(text.spanStyles.any { it.item.fontWeight == FontWeight.Bold && it.start == 0 && it.end == 6 })
        compose.onNodeWithText("First", substring = true).assertIsDisplayed()
        compose.onNodeWithText("val answer = 42", substring = true).assertIsDisplayed()
        compose.runOnIdle { answer.value = "# Updated\n\n**Completed**" }
        waitForText("Completed")
        compose.onNodeWithText("Updated").assertIsDisplayed()
    }

    @Test
    fun markdownAndBareLinksDispatchAndroidViewIntents() {
        Intents.init()
        try {
            Intents.intending(hasAction(Intent.ACTION_VIEW)).respondWith(ActivityResult(Activity.RESULT_OK, null))
            compose.setContent {
                PiChatScreen(ChatState(phase = ChatPhase.Ready, messages = listOf(
                    ChatMessage(ChatRole.Assistant, "[Website](https://example.com/page)\n\n[Call](tel:123456789)\n\n[Email](mailto:hello@example.com)\n\n[App](mybot-test://item/42)\n\nhttps://example.org/plain"),
                )), {})
            }
            for ((label, uri) in listOf(
                "Website" to "https://example.com/page",
                "Call" to "tel:123456789",
                "Email" to "mailto:hello@example.com",
                "App" to "mybot-test://item/42",
                "https://example.org/plain" to "https://example.org/plain",
            )) {
                waitForText(label)
                tapLink(label)
                Intents.intended(allOf(hasAction(Intent.ACTION_VIEW), hasData(uri)))
            }
        } finally {
            Intents.release()
        }
    }

    @Test
    fun tablesRenderAndPhoneLinkOpensRegisteredApp() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun shell(command: String) = instrumentation.uiAutomation.executeShellCommand(command).use {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText()
        }
        val handler = shell("cmd package resolve-activity --brief -a android.intent.action.VIEW -d tel:123456789")
            .trim().lineSequence().last().substringBefore('/')
        assertTrue("A phone app must be registered on the test device", handler.contains('.'))
        compose.setContent {
            PiChatScreen(ChatState(phase = ChatPhase.Ready, messages = listOf(
                ChatMessage(ChatRole.Assistant, "# Markdown answer\n\n**Bold** and *italic* with `code`.\n\n- First item\n- Second item\n\n| Name | Value |\n| --- | --- |\n| Result | 42 |\n\n[Call](tel:123456789)"),
            )), {})
        }
        waitForText("Call")
        val screenshot = File(instrumentation.targetContext.getExternalFilesDir(null), "chat-markdown.png")
        FileOutputStream(screenshot).use {
            assertTrue(instrumentation.uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        compose.onNodeWithText("Result", substring = true).assertIsDisplayed()
        compose.onNodeWithText("42", substring = true).assertIsDisplayed()
        tapLink("Call")
        try {
            compose.waitUntil(5_000) {
                shell("dumpsys activity activities").lineSequence().any {
                    it.contains("ResumedActivity") && it.contains(handler)
                }
            }
        } finally {
            shell("input keyevent KEYCODE_BACK")
        }
    }

    private fun tapLink(label: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        val node = compose.onNodeWithText(label)
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        node.performTouchInput { click(layouts.single().getBoundingBox(0).center) }
    }

    private fun waitForText(text: String) {
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
