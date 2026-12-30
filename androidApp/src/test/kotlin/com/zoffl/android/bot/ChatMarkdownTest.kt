package com.zoffl.android.bot

import android.app.Application
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import android.app.Activity
import android.app.Instrumentation.ActivityResult
import android.content.Intent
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
import androidx.core.net.toUri
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.espresso.intent.matcher.IntentMatchers.hasData
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatMessage
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.ChatTestScreen as ChatScreen
import org.hamcrest.Description
import org.hamcrest.Matcher
import org.hamcrest.Matchers.allOf
import org.hamcrest.TypeSafeMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class ChatMarkdownTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test
    fun answersRenderMarkdownAndUpdateWhileStreaming() {
        val answer = mutableStateOf("# Heading\n\n**Strong** and *emphasis*\n\n- First\n- Second\n\n`inline`\n\n```kotlin\nval answer = 42\n```")
        compose.setContent {
            ChatScreen(ChatState.Responding(ChatConversationData(messages = listOf(
                ChatMessage(ChatRole.User, "Keep **my input** literal"),
                ChatMessage(ChatRole.Assistant, answer.value),
            ))), {})
        }
        waitForText("Heading")
        compose.onNodeWithText("Heading").assertIsDisplayed()
        compose.onNodeWithText("Keep **my input** literal").assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Strong and emphasis").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        val text = layouts.single().layoutInput.text
        assertTrue(text.spanStyles.any { it.item.fontWeight == FontWeight.Bold && it.start == 0 && it.end == 6 })
        compose.onNodeWithText("First", substring = true).assertIsDisplayed()
        compose.onNodeWithText("val answer = 42", substring = true).assertIsDisplayed()
        compose.runOnIdle { answer.value = "# Updated\n\n**Completed**" }
        waitForText("Completed")
        compose.onNodeWithText("Updated").assertIsDisplayed()
    }

    @Test
    fun orderedListNumbersShareTheItemBaseline() {
        compose.setContent {
            ChatScreen(ChatState.Ready(ChatConversationData(messages = listOf(
                ChatMessage(ChatRole.Assistant, "9. Apple\n10. Banana"),
            ))), {})
        }
        waitForText("Banana")
        assertEquals("Apple and its number must share a baseline", textBaseline("Apple"), textBaseline("9."), 1f)
        assertEquals("Banana and its number must share a baseline", textBaseline("Banana"), textBaseline("10."), 1f)
    }

    @Test
    fun markdownAndBareLinksOpenWebUrlsInDefaultSystemBrowserAndAppLinksDirectly() {
        Intents.init()
        try {
            Intents.intending(hasAction(Intent.ACTION_VIEW)).respondWith(ActivityResult(Activity.RESULT_OK, null))
            compose.setContent {
                ChatScreen(ChatState.Ready(ChatConversationData(messages = listOf(
                    ChatMessage(
                        ChatRole.Assistant,
                        "[Website](https://example.com/page)\n\n[Legacy](http://example.net/article)\n\n[Call](tel:123456789)\n\n[Email](mailto:hello@example.com)\n\n[App](app-test://item/42)\n\nhttps://example.org/plain",
                    ),
                ))), {})
            }
            for ((label, uri) in listOf(
                "Website" to "https://example.com/page",
                "Legacy" to "http://example.net/article",
                "https://example.org/plain" to "https://example.org/plain",
            )) {
                waitForText(label)
                tapLink(label)
                Intents.intended(
                    allOf(
                        hasAction(Intent.ACTION_VIEW),
                        hasData(uri),
                        hasDefaultBrowserSelector(),
                    ),
                )
            }
            for ((label, uri) in listOf(
                "Call" to "tel:123456789",
                "Email" to "mailto:hello@example.com",
                "App" to "app-test://item/42",
            )) {
                waitForText(label)
                tapLink(label)
                Intents.intended(allOf(hasAction(Intent.ACTION_VIEW), hasData(uri), hasNoSelector()))
            }
        } finally {
            Intents.release()
        }
    }

    @Test
    fun linkOpenFailureDisplaysDistinctErrorsForBrowserAndAppLinksWithoutCrashing() {
        val app = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(app).checkActivities(true)
        compose.setContent {
            ChatScreen(ChatState.Ready(ChatConversationData(messages = listOf(
                ChatMessage(ChatRole.Assistant, "[BrokenWeb](https://example.com/missing)\n\n[BrokenApp](app-test://missing/1)"),
            ))), {})
        }
        waitForText("BrokenWeb")
        tapLink("BrokenWeb")
        waitForText("Could not open the browser.")
        compose.onNodeWithText("Could not open the browser.").assertIsDisplayed()
        tapLink("BrokenApp")
        waitForText("Could not open the link.")
        compose.onNodeWithText("Could not open the link.").assertIsDisplayed()
        assertNull(Shadows.shadowOf(app).nextStartedActivity)
    }

    private fun hasDefaultBrowserSelector(): Matcher<Intent> = object : TypeSafeMatcher<Intent>() {
        override fun describeTo(description: Description) {
            description.appendText("Intent with default browser selector")
        }

        override fun matchesSafely(item: Intent): Boolean {
            val selector = item.selector ?: return false
            return item.hasCategory(Intent.CATEGORY_BROWSABLE) &&
                selector.action == Intent.ACTION_VIEW &&
                selector.hasCategory(Intent.CATEGORY_BROWSABLE) &&
                selector.data == "https://".toUri()
        }
    }

    private fun hasNoSelector(): Matcher<Intent> = object : TypeSafeMatcher<Intent>() {
        override fun describeTo(description: Description) {
            description.appendText("Intent without selector")
        }

        override fun matchesSafely(item: Intent): Boolean = item.selector == null
    }

    private fun tapLink(label: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        val node = compose.onNodeWithText(label)
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        node.performTouchInput { click(layouts.single().getBoundingBox(0).center) }
    }

    private fun textBaseline(text: String): Float {
        val layouts = mutableListOf<TextLayoutResult>()
        val node = compose.onNodeWithText(text, substring = true).assertIsDisplayed()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        return node.fetchSemanticsNode().boundsInRoot.top + layouts.single().firstBaseline
    }

    private fun waitForText(text: String) {
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
